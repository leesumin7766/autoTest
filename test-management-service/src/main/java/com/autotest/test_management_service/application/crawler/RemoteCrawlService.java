package com.autotest.test_management_service.application.crawler;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Value;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.autotest.test_management_service.exception.TestManagementErrorCode;
import com.autotest.test_management_service.exception.TestManagementException;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

@Service
public class RemoteCrawlService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PlaywrightSetupService setups;
    private final PlaywrightCredentialCipher cipher;
    private final SubmissionRepository submissions;
    private final TransactionTemplate tx;
    private final LocalCrawlDispatcher local;
    // 수집 중 스스로 판단하지 못한 항목을 Claude(manual-review-service)에 묻는다. 실행기는 짧게 여러 번 결과를 물어본다.
    private final String reviewEndpoint, reviewToken;
    /** 01 자료로 만든 제품 지식: 막힌 메뉴를 풀 때 LLM 이 메뉴 구성을 알고 답하도록 함께 보낸다. */
    private final com.autotest.test_management_service.application.service.ProductKnowledgeService knowledge;
    private final HttpClient http=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private final ExecutorService reviewer=Executors.newFixedThreadPool(2);
    private final ConcurrentHashMap<UUID,CompletableFuture<ObjectNode>> reviews=new ConcurrentHashMap<>();
    static final Set<String> REVIEW_KINDS=Set.of("NO_STATE_CHANGE","LOAD_TIMEOUT","NAVIGATION_FAILED");
    static final Set<String> REVIEW_VERDICTS=Set.of("EXPECTED","RETRY","NO_RESPONSE","UNKNOWN");
    /** 검토자: LLM(이전 기록은 CLAUDE)과 수집기 자체 재확인(RECHECK). 모델 이름은 표시용으로만 남긴다. */
    static final Set<String> REVIEWERS=Set.of("LLM","CLAUDE","RECHECK");
    static final String REVIEW_MODEL="[A-Za-z0-9:._/-]{1,80}";
    private static final Set<String> FAILURES=Set.of("LOGIN_FAILED","LOGIN_CONFIRMATION_REQUIRED","LOGIN_METHOD_UNSUPPORTED",
            "TARGET_UNREACHABLE","CERTIFICATE_ERROR","CRAWL_FAILED","AGENT_DISCONNECTED","CAPTURE_TOO_LARGE",
            "LOGIN_NOT_CONFIRMED","LOCAL_RUNNER_UNAVAILABLE","CONNECTION_SCOPE_BLOCKED","PAGE_LOAD_TIMEOUT","CRAWL_LANGUAGE_RESTART_REQUIRED","SESSION_EXPIRED","SESSION_CAPTURE_CANCELED",
            "LOGIN_REQUEST_BLOCKED","LOGIN_SELECTOR_INVALID","LOGIN_REJECTED","LOGIN_SESSION_LOST");
    public RemoteCrawlService(JdbcTemplate jdbc,ObjectMapper mapper,PlaywrightSetupService setups,
            PlaywrightCredentialCipher cipher,SubmissionRepository submissions,PlatformTransactionManager manager,LocalCrawlDispatcher local,
            com.autotest.test_management_service.application.service.ProductKnowledgeService knowledge,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}")String reviewEndpoint,
            @Value("${product-description.internal-token:}")String reviewToken) {
        this.jdbc=jdbc; this.mapper=mapper; this.setups=setups; this.cipher=cipher; this.submissions=submissions;
        this.tx=new TransactionTemplate(manager);
        this.local=local;
        this.knowledge=knowledge;
        this.reviewEndpoint=reviewEndpoint; this.reviewToken=reviewToken;
    }
    @jakarta.annotation.PreDestroy public void closeReviewer(){reviewer.shutdownNow();}
    private ProductDescriptionException error(HttpStatus status,String code,String message) {
        return new ProductDescriptionException(status,code,message);
    }
    public record Agent(UUID agentId,String name,boolean online,Instant lastSeenAt,boolean busy) { }
    public record Provisioned(Agent agent,String token) {
        @Override public String toString() { return "ProvisionedAgent[redacted]"; }
    }
    public List<Agent> agents(long member) {
        recover();
        return jdbc.query("""
                SELECT a.*, last_seen_at>now()-interval '30 seconds' AS online,
                    EXISTS(SELECT 1 FROM playwright_crawl_jobs j WHERE j.agent_id=a.agent_id AND j.status IN ('QUEUED','RUNNING')) AS busy
                FROM crawl_agents a WHERE member_id=? AND disabled=false ORDER BY created_at
                """,(rs,n)->new Agent(rs.getObject("agent_id",UUID.class),rs.getString("name"),rs.getBoolean("online"),
                        rs.getTimestamp("last_seen_at")==null?null:rs.getTimestamp("last_seen_at").toInstant(),rs.getBoolean("busy")),member);
    }
    public Provisioned provision(long member,String name) {
        if(name==null || name.isBlank() || name.length()>160) throw error(HttpStatus.BAD_REQUEST,"AGENT_NAME_INVALID","실행 PC 이름을 입력해 주세요.");
        if(jdbc.queryForObject("SELECT count(*) FROM crawl_agents WHERE member_id=? AND disabled=false",Integer.class,member)>=20)
            throw error(HttpStatus.CONFLICT,"AGENT_LIMIT","실행기는 회원별로 최대 20개까지 등록할 수 있습니다.");
        UUID id=UUID.randomUUID(); byte[] key=new byte[32]; new SecureRandom().nextBytes(key);
        String token=Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        jdbc.update("INSERT INTO crawl_agents(agent_id,member_id,name,secret_ciphertext) VALUES (?,?,?,?)",id,member,name.trim(),cipher.encrypt(id,token));
        return new Provisioned(new Agent(id,name.trim(),false,null,false),token);
    }
    public void revoke(long member,UUID agent) {
        tx.executeWithoutResult(status->{
            if(jdbc.update("UPDATE crawl_agents SET disabled=true,secret_ciphertext='' WHERE agent_id=? AND member_id=? AND disabled=false",agent,member)==0)
                throw error(HttpStatus.NOT_FOUND,"AGENT_NOT_FOUND","실행기를 찾을 수 없습니다.");
            jdbc.update("UPDATE playwright_crawl_jobs SET status='CANCELED',password_ciphertext=NULL,updated_at=now() WHERE agent_id=? AND status IN ('QUEUED','RUNNING')",agent);
        });
    }
    public void seen(UUID agent) { jdbc.update("UPDATE crawl_agents SET last_seen_at=now() WHERE agent_id=? AND disabled=false",agent); }
    private void owner(UUID submission,long member) {
        var rows=jdbc.query("SELECT member_id FROM submissions WHERE submission_id=?",(rs,n)->rs.getLong(1),submission);
        if(rows.isEmpty()) throw error(HttpStatus.NOT_FOUND,"SUBMISSION_NOT_FOUND","문서 세트를 찾을 수 없습니다.");
        if(rows.getFirst()!=member) throw error(HttpStatus.FORBIDDEN,"FORBIDDEN","이 문서 세트에 접근할 수 없습니다.");
    }
    private void recover() {
        jdbc.update("""
                UPDATE playwright_crawl_jobs SET status='FAILED',error_code=CASE WHEN execution_mode='LOCAL' THEN 'LOCAL_RUNNER_UNAVAILABLE' ELSE 'AGENT_DISCONNECTED' END,password_ciphertext=NULL,updated_at=now()
                WHERE (status='RUNNING' AND lease_expires_at<now()) OR (status='QUEUED' AND created_at<now()-interval '10 minutes')
                """);
    }
    /**
     * 작업이 겹쳐 거절할 때 무엇과 겹쳤는지 알려 준다. 같은 문서 세트·같은 실행 PC·이 서버의 로컬 실행기(전체 공용 1개) 순으로 찾는다.
     * 다른 사용자의 작업이면 문서 세트와 작업 번호는 숨기고 상태·시작 시각·자동 정리 시각만 준다.
     */
    TestManagementException alreadyActive(long member,UUID submission,UUID agent,String mode){
        var rows=jdbc.query("""
                SELECT job_id,submission_id,member_id,status,purpose,execution_mode,created_at,lease_expires_at,
                       CASE WHEN submission_id=? THEN 'SUBMISSION' WHEN agent_id IS NOT NULL AND agent_id=? THEN 'AGENT' ELSE 'LOCAL' END AS scope
                FROM playwright_crawl_jobs
                WHERE status IN ('QUEUED','RUNNING') AND (submission_id=? OR (agent_id IS NOT NULL AND agent_id=?) OR (?='LOCAL' AND execution_mode='LOCAL'))
                ORDER BY CASE WHEN submission_id=? THEN 0 WHEN agent_id=? THEN 1 ELSE 2 END,created_at LIMIT 1
                """,(rs,n)->{
            var value=new java.util.LinkedHashMap<String,Object>();
            boolean mine=rs.getLong("member_id")==member;
            value.put("activeJobMine",mine);value.put("activeScope",rs.getString("scope"));
            if(mine){value.put("activeJobId",rs.getString("job_id"));value.put("activeSubmissionId",rs.getString("submission_id"));}
            value.put("activeStatus",rs.getString("status"));value.put("activePurpose",rs.getString("purpose"));value.put("activeExecutionMode",rs.getString("execution_mode"));
            value.put("activeStartedAt",rs.getTimestamp("created_at").toInstant().toString());
            // 실행기가 응답하지 않으면 RUNNING 은 임대 만료 때, QUEUED 는 만든 지 10분 뒤에 recover() 가 정리한다
            var lease=rs.getTimestamp("lease_expires_at");
            value.put("activeReleaseAt",("RUNNING".equals(rs.getString("status"))&&lease!=null?lease.toInstant():rs.getTimestamp("created_at").toInstant().plus(java.time.Duration.ofMinutes(10))).toString());
            return (java.util.Map<String,Object>)value;
        },submission,agent,submission,agent,mode,submission,agent);
        return rows.isEmpty()?new TestManagementException(TestManagementErrorCode.CRAWL_ALREADY_ACTIVE)
            :new TestManagementException(TestManagementErrorCode.CRAWL_ALREADY_ACTIVE,rows.getFirst());
    }
    public ObjectNode start(UUID submission,long member,UUID agentId) {
        return start(submission,member,agentId,"REMOTE","CRAWL",null);
    }
    public ObjectNode start(UUID submission,long member,UUID agentId,String executionMode,String purpose,PlaywrightSetupService.SetupRequest draft) {
        return start(submission,member,agentId,executionMode,purpose,draft,null);
    }
    public ObjectNode resume(UUID submission,long member,UUID job,UUID agent,String mode){
        return start(submission,member,agent,mode,"CRAWL",null,job);
    }
    public ObjectNode retry(UUID submission,long member,UUID job,UUID agent,String mode,java.util.List<String> keys,String scope){
        if(keys==null||keys.isEmpty()||keys.size()>500||keys.stream().anyMatch(k->k==null||k.isBlank())||!Set.of("SELF","SUBTREE").contains(scope==null?"":scope))
            throw error(HttpStatus.BAD_REQUEST,"CRAWL_REQUEST_INVALID","재수집할 메뉴와 범위를 선택해 주세요.");
        var selection=mapper.createObjectNode().put("scope",scope);selection.set("keys",mapper.valueToTree(keys));
        return start(submission,member,agent,mode,"CRAWL",null,job,selection);
    }
    private ObjectNode start(UUID submission,long member,UUID agentId,String executionMode,String purpose,PlaywrightSetupService.SetupRequest draft,UUID resume) {
        return start(submission,member,agentId,executionMode,purpose,draft,resume,null);
    }
    private ObjectNode start(UUID submission,long member,UUID agentId,String executionMode,String purpose,PlaywrightSetupService.SetupRequest draft,UUID resume,JsonNode selection) {
        if(!Set.of("LOCAL","REMOTE").contains(executionMode) || !Set.of("CONNECTION","LOGIN","CRAWL").contains(purpose))
            throw error(HttpStatus.BAD_REQUEST,"CRAWL_REQUEST_INVALID","실행 위치와 테스트 유형을 확인해 주세요.");
        recover(); owner(submission,member);
        var available=agents(member).stream().filter(a->a.online()&&!a.busy()).toList();
        UUID selected=agentId;
        if(selected==null && available.size()==1 && "REMOTE".equals(executionMode)) selected=available.getFirst().agentId();
        if("LOCAL".equals(executionMode)) selected=null;
        UUID agent=selected;
        if("REMOTE".equals(executionMode) && (agent==null || available.stream().noneMatch(a->a.agentId().equals(agent))))
            throw error(HttpStatus.CONFLICT,"AGENT_NOT_READY","연결된 실행 PC를 선택해 주세요. 실행기가 하나면 자동 선택합니다.");
        UUID id=UUID.randomUUID();
        try {
            tx.executeWithoutResult(status->{
                submissions.findByIdForUpdate(SubmissionId.of(submission)).orElseThrow();
                var prepared="CRAWL".equals(purpose)?null:setups.prepareCheck(submission,member,draft,"CONNECTION".equals(purpose));
                var setup=prepared==null?setups.get(submission,member):prepared.setup();
                if(setup==null || setup.stale()) throw error(HttpStatus.CONFLICT,"SETUP_REQUIRED","접속 설정을 먼저 저장해 주세요.");
                if(!Set.of("NONE","FORM_AUTO","BASIC_AUTH","SSO").contains(setup.loginMethod()))
                    throw error(HttpStatus.CONFLICT,"LOGIN_METHOD_UNSUPPORTED","현재 자동 실행은 일반 로그인·Basic 인증·세션 로그인·로그인 없음만 지원합니다.");
                boolean capture=prepared!=null&&prepared.captureSession();
                if(capture&&(!"LOGIN".equals(purpose)||!"REMOTE".equals(executionMode)))
                    throw error(HttpStatus.BAD_REQUEST,"SESSION_CAPTURE_REMOTE_ONLY","직접 로그인은 원격 PC 실행기에서만 할 수 있습니다. 그 PC에 브라우저 창이 열립니다.");
                String password=prepared==null?jdbc.queryForObject("SELECT password_ciphertext FROM playwright_crawl_setups WHERE submission_id=?",String.class,submission):prepared.passwordCiphertext();
                if(!"NONE".equals(setup.loginMethod()) && password==null && !capture) throw error(HttpStatus.CONFLICT,"PLAYWRIGHT_PASSWORD_REQUIRED","로그인 비밀번호를 저장해 주세요.");
                ObjectNode snapshot=(ObjectNode)mapper.valueToTree(setup);ObjectNode continuation=null;
                if(capture)snapshot.put("captureSession",true);
                if(resume!=null){
                    var originals=jdbc.query("SELECT setup_snapshot::text,document_digest,status,page_count,screenshot_bytes,updated_at,crawl_result::text,created_at FROM playwright_crawl_jobs WHERE job_id=? AND submission_id=? AND member_id=? AND purpose='CRAWL' FOR UPDATE",(rs,n)->{
                        var value=mapper.createObjectNode();value.set("setup",parse(rs.getString(1)));value.put("digest",rs.getString(2).trim()).put("status",rs.getString(3)).put("count",rs.getInt(4)).put("bytes",rs.getLong(5));value.put("createdAt",rs.getTimestamp(8).toInstant().toString()).put("updatedAt",rs.getTimestamp(6).toInstant().toString());value.set("crawlResult",rs.getString(7)==null?mapper.createObjectNode():parse(rs.getString(7)));return value;
                    },resume,submission,member);
                    if(originals.isEmpty())throw error(HttpStatus.NOT_FOUND,"CRAWL_NOT_FOUND","이어서 진행할 수집을 찾을 수 없습니다.");
                    var old=originals.getFirst();
                    if(Set.of("QUEUED","RUNNING").contains(old.path("status").asText()))throw error(HttpStatus.CONFLICT,"CRAWL_ALREADY_ACTIVE","기존 작업을 중단한 뒤 이어서 진행하세요.");
                    if(!old.path("digest").asText().equals(setups.verifiedDigest(submission,member))||!resumeIdentity(old.path("setup")).equals(resumeIdentity(snapshot)))throw error(HttpStatus.CONFLICT,"CRAWL_SOURCE_CHANGED","문서·대상·접속·수집 범위가 변경되었습니다. 새 수집을 시작하세요.");
                    if(old.path("count").asInt()>=500||old.path("bytes").asLong()>=64L*1024*1024)throw error(HttpStatus.CONFLICT,"CRAWL_RESUME_LIMIT","보존할 화면이 작업 저장 한도에 도달했습니다. 수집 범위를 나눠 새 수집을 시작하세요.");
                    ((ObjectNode)snapshot.path("automation")).put("maxPages",Math.min(500,old.path("count").asInt()+snapshot.path("automation").path("maxPages").asInt(100)));
                    continuation=mapper.createObjectNode().put("resumedFrom",resume.toString()).put("elapsedMs",elapsed(old)).put("segmentStartedAt",Instant.now().toString()).put("preservedCount",old.path("count").asInt());
                    continuation.set("skipped",old.path("crawlResult").path("skipped").isArray()?old.path("crawlResult").path("skipped").deepCopy():mapper.createArrayNode());
                    if(selection!=null){
                        var targets=mapper.createArrayNode();var wanted=new HashSet<String>();selection.path("keys").forEach(k->wanted.add(k.asText()));
                        for(var item:old.path("crawlResult").path("skipped"))if(wanted.remove(item.path("menuKey").asText())){
                            if(!item.path("path").isArray()||item.path("path").isEmpty())throw error(HttpStatus.BAD_REQUEST,"CRAWL_REQUEST_INVALID","경로 정보가 없는 항목은 전체 이어서 수집을 이용해 주세요.");
                            var target=targets.addObject().put("menuKey",item.path("menuKey").asText());target.set("path",item.path("path").deepCopy());
                        }
                        if(!wanted.isEmpty())throw error(HttpStatus.BAD_REQUEST,"CRAWL_REQUEST_INVALID","원본 수집의 미완료 항목만 선택할 수 있습니다.");
                        var retry=snapshot.putObject("retrySelection").put("scope",selection.path("scope").asText());retry.set("targets",targets);
                        continuation.set("retrySelection",retry.deepCopy());
                    }
                }
                jdbc.update("""
                        INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,agent_id,status,setup_snapshot,password_ciphertext,document_digest,created_at,execution_mode,purpose)
                        VALUES (?,?,?,?,'QUEUED',?::jsonb,?,?,clock_timestamp(),?,?)
                        """,id,submission,member,agent,json(snapshot),password,setups.verifiedDigest(submission,member),executionMode,purpose);
                if(resume!=null){
                    jdbc.update("INSERT INTO playwright_crawl_pages(job_id,page_index,url,title,body_text,elements,links,screenshot,navigation,screen_state,nav_transition) SELECT ?,page_index,url,title,body_text,elements,links,screenshot,navigation,screen_state,nav_transition FROM playwright_crawl_pages WHERE job_id=?",id,resume);
                    jdbc.update("UPDATE playwright_crawl_jobs SET page_count=(SELECT count(*) FROM playwright_crawl_pages WHERE job_id=?),screenshot_bytes=(SELECT COALESCE(sum(octet_length(screenshot)),0) FROM playwright_crawl_pages WHERE job_id=?),crawl_result=?::jsonb WHERE job_id=?",id,id,json(continuation),id);
                }
            });
        } catch(DuplicateKeyException busy) { throw alreadyActive(member,submission,agent,executionMode); }
        if("LOCAL".equals(executionMode)) {
            ObjectNode payload;
            try {
                payload=tx.execute(status->{
                    var rows=jdbc.query("SELECT job_id,submission_id,member_id,document_digest,setup_snapshot::text,password_ciphertext,purpose FROM playwright_crawl_jobs WHERE job_id=? AND status='QUEUED' FOR UPDATE",
                            (rs,n)->new Pending(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getLong(3),rs.getString(4).trim(),rs.getString(5),rs.getString(6),rs.getString(7)),id);
                    return claimJob(rows.getFirst());
                });
            } catch(RuntimeException failure) {
                // 작업 행은 이미 커밋됐다. 넘기기(비밀번호 복호화 등)가 실패하면 QUEUED 로 남겨 10분간 다음 요청을 막지 않도록 바로 실패 처리한다
                String code=failure instanceof ProductDescriptionException known?known.code():"LOCAL_RUNNER_UNAVAILABLE";
                jdbc.update("UPDATE playwright_crawl_jobs SET status='FAILED',error_code=?,password_ciphertext=NULL,updated_at=now() WHERE job_id=? AND status='QUEUED'",code,id);
                throw failure;
            }
            if(payload.has("jobId")) local.dispatch(payload,code->jdbc.update("UPDATE playwright_crawl_jobs SET status='FAILED',error_code=?,password_ciphertext=NULL,updated_at=now() WHERE job_id=? AND status='RUNNING'",code,id));
        }
        return status(submission,member);
    }
    public ObjectNode status(UUID submission,long member) {
        owner(submission,member); recover();
        var rows=jdbc.query("""
                SELECT j.job_id,j.status,j.page_count,j.screenshot_bytes,j.error_code,j.stop_reason,j.purpose,j.execution_mode,j.created_at,j.updated_at,j.check_result,j.crawl_result,
                       j.check_trace IS NOT NULL AS has_trace,COALESCE(a.name,'현재 서버') AS agent_name FROM playwright_crawl_jobs j LEFT JOIN crawl_agents a USING(agent_id)
                WHERE submission_id=? ORDER BY j.created_at DESC
                """,(rs,n)->{
                    ObjectNode value=mapper.createObjectNode();
                    value.put("jobId",rs.getString("job_id")); value.put("status",rs.getString("status"));
                    value.put("agentName",rs.getString("agent_name")); value.put("pageCount",rs.getInt("page_count"));
                    value.put("errorCode",rs.getString("error_code")); value.put("stopReason",rs.getString("stop_reason"));
                    value.put("purpose",rs.getString("purpose"));value.put("executionMode",rs.getString("execution_mode"));
                    value.put("createdAt",rs.getTimestamp("created_at").toInstant().toString()).put("updatedAt",rs.getTimestamp("updated_at").toInstant().toString());
                    value.set("result",rs.getString("check_result")==null?mapper.nullNode():parse(rs.getString("check_result")));
                    value.set("crawlResult",rs.getString("crawl_result")==null?mapper.nullNode():parse(rs.getString("crawl_result")));
                    value.put("elapsedMs",elapsed(value));
                    value.put("hasTrace",rs.getBoolean("has_trace"));
                    value.put("resumeAvailable","CRAWL".equals(rs.getString("purpose"))&&!Set.of("QUEUED","RUNNING").contains(rs.getString("status"))&&rs.getInt("page_count")<500&&rs.getLong("screenshot_bytes")<64L*1024*1024&&(!"COMPLETED".equals(rs.getString("status"))||!"DONE".equals(rs.getString("stop_reason"))||"INCOMPLETE".equals(value.path("crawlResult").path("coverageStatus").asText())));
                    return value;
                },submission);
        ObjectNode result=mapper.createObjectNode();
        var crawl=rows.stream().filter(row->"CRAWL".equals(row.path("purpose").asText())).findFirst();
        result.set("job",crawl.isEmpty()?mapper.nullNode():crawl.get());
        ObjectNode checks=result.putObject("checks");
        for(String type:List.of("CONNECTION","LOGIN")) rows.stream().filter(row->type.equals(row.path("purpose").asText())).findFirst().ifPresent(row->checks.set(type,row));
        if(crawl.isPresent()) {
            UUID job=UUID.fromString(crawl.get().path("jobId").asText());
            result.set("pages",mapper.valueToTree(jdbc.query("SELECT page_index,url,title,screen_state::text,nav_transition::text FROM playwright_crawl_pages WHERE job_id=? ORDER BY page_index",
                    (rs,n)->new PageSummary(rs.getInt(1),rs.getString(2),rs.getString(3),parse(rs.getString(4)),parse(rs.getString(5))),job)));
        } else result.putArray("pages");
        return result;
    }
    public record PageSummary(int pageIndex,String url,String title,JsonNode screenState,JsonNode transition) { }
    /** 연결·로그인 테스트 한 건의 과정(단계별 화면 포함). 진행 중에도 읽을 수 있다 */
    public ObjectNode trace(UUID submission,long member,UUID job){
        owner(submission,member);
        var rows=jdbc.query("SELECT status,error_code,check_trace::text,check_result::text FROM playwright_crawl_jobs WHERE job_id=? AND submission_id=? AND purpose<>'CRAWL'",
                (rs,n)->{ObjectNode value=mapper.createObjectNode().put("jobId",job.toString()).put("status",rs.getString(1)).put("errorCode",rs.getString(2));
                    value.set("trace",rs.getString(3)==null?mapper.nullNode():parse(rs.getString(3)));
                    value.set("result",rs.getString(4)==null?mapper.nullNode():parse(rs.getString(4)));return value;},job,submission);
        if(rows.isEmpty())throw error(HttpStatus.NOT_FOUND,"CRAWL_JOB_NOT_FOUND","테스트 기록을 찾을 수 없습니다.");
        return rows.getFirst();
    }
    public ObjectNode menuTree(UUID submission,long member,UUID job) {
        owner(submission,member);
        var states=jdbc.query("SELECT status FROM playwright_crawl_jobs WHERE job_id=? AND submission_id=? AND purpose='CRAWL'",
                (rs,n)->rs.getString(1),job,submission);
        if(states.isEmpty()) throw error(HttpStatus.NOT_FOUND,"CRAWL_NOT_FOUND","수집 작업을 찾을 수 없습니다.");
        var pages=jdbc.query("SELECT page_index,url,title,navigation::text,screen_state::text,nav_transition::text FROM playwright_crawl_pages WHERE job_id=? ORDER BY page_index",
                (rs,n)->new CapturedMenuTree.Page(rs.getInt(1),rs.getString(2),rs.getString(3),parse(rs.getString(4)),parse(rs.getString(5)),parse(rs.getString(6))),job);
        return CapturedMenuTree.build(mapper,pages).put("jobId",job.toString()).put("crawlStatus",states.getFirst());
    }
    public void cancel(UUID submission,long member,UUID job) {
        owner(submission,member);
        jdbc.update("UPDATE playwright_crawl_jobs SET status='CANCELED',password_ciphertext=NULL,updated_at=now() WHERE job_id=? AND submission_id=? AND status IN ('QUEUED','RUNNING')",job,submission);
    }
    public byte[] screenshot(UUID submission,long member,UUID job,int index) {
        owner(submission,member);
        var rows=jdbc.query("""
                SELECT p.screenshot FROM playwright_crawl_pages p JOIN playwright_crawl_jobs j USING(job_id)
                WHERE j.submission_id=? AND p.job_id=? AND p.page_index=?
                """,(rs,n)->rs.getBytes(1),submission,job,index);
        if(rows.isEmpty()) throw error(HttpStatus.NOT_FOUND,"PAGE_NOT_FOUND","수집 화면을 찾을 수 없습니다.");
        return rows.getFirst();
    }
    public JsonNode evidence(UUID submission,long member,UUID job,int index) {
        owner(submission,member);
        var rows=jdbc.query("""
                SELECT p.url,p.title,p.body_text,p.elements::text,p.links::text,p.navigation::text,p.screen_state::text,p.nav_transition::text FROM playwright_crawl_pages p
                JOIN playwright_crawl_jobs j USING(job_id) WHERE j.submission_id=? AND p.job_id=? AND p.page_index=?
                """,(rs,n)->{
                    var value=mapper.createObjectNode(); value.put("url",rs.getString(1));value.put("title",rs.getString(2));
                    value.put("bodyText",rs.getString(3));value.set("elements",parse(rs.getString(4)));value.set("links",parse(rs.getString(5)));value.set("navigation",parse(rs.getString(6)));
                    value.set("screenState",parse(rs.getString(7)));value.set("transition",parse(rs.getString(8)));return value;
                },submission,job,index);
        if(rows.isEmpty()) throw error(HttpStatus.NOT_FOUND,"PAGE_NOT_FOUND","수집 화면을 찾을 수 없습니다.");
        return rows.getFirst();
    }
    public ObjectNode claim(UUID agent) {
        return claim(agent,false);
    }
    public ObjectNode claim(UUID agent,boolean supportsResume) {
        return claim(agent,supportsResume,false);
    }
    public ObjectNode claim(UUID agent,boolean supportsResume,boolean supportsRetry) {return claim(agent,supportsResume,supportsRetry,false);}
    public ObjectNode claim(UUID agent,boolean supportsResume,boolean supportsRetry,boolean supportsSession) {
        seen(agent); recover();
        return tx.execute(status->{
            var rows=jdbc.query("SELECT job_id,submission_id,member_id,document_digest,setup_snapshot::text,password_ciphertext,purpose FROM playwright_crawl_jobs WHERE agent_id=? AND status='QUEUED' ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED",
                    (rs,n)->new Pending(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getLong(3),rs.getString(4).trim(),rs.getString(5),rs.getString(6),rs.getString(7)),agent);
            if(rows.isEmpty()) return mapper.createObjectNode();
            var pending=rows.getFirst();
            if("SSO".equals(parse(pending.snapshot()).path("loginMethod").asText())&&!supportsSession){
                jdbc.update("UPDATE playwright_crawl_jobs SET status='FAILED',error_code='AGENT_UPDATE_REQUIRED',password_ciphertext=NULL,updated_at=now() WHERE job_id=?",pending.id());return mapper.createObjectNode();
            }
            if(parse(pending.snapshot()).has("retrySelection")&&!supportsRetry){
                jdbc.update("UPDATE playwright_crawl_jobs SET status='FAILED',error_code='AGENT_UPDATE_REQUIRED',password_ciphertext=NULL,updated_at=now() WHERE job_id=?",pending.id());return mapper.createObjectNode();
            }
            if(!supportsResume&&jdbc.queryForObject("SELECT page_count FROM playwright_crawl_jobs WHERE job_id=?",Integer.class,pending.id())>0){
                jdbc.update("UPDATE playwright_crawl_jobs SET status='FAILED',error_code='AGENT_UPDATE_REQUIRED',password_ciphertext=NULL,updated_at=now() WHERE job_id=?",pending.id());return mapper.createObjectNode();
            }
            return claimJob(pending);
        });
    }
    private ObjectNode claimJob(Pending job) {
            try {
                if(!job.digest().equals(setups.verifiedDigest(job.submission(),job.member()))) throw new IllegalStateException();
            } catch(Exception changed) {
                jdbc.update("UPDATE playwright_crawl_jobs SET status='FAILED',error_code='DOCUMENT_VERSION_MISMATCH',password_ciphertext=NULL,updated_at=now() WHERE job_id=?",job.id());
                return mapper.createObjectNode();
            }
            UUID token=UUID.randomUUID();
            ObjectNode payload=(ObjectNode)parse(job.snapshot());
            if(job.password()!=null){
                String secret=cipher.decrypt(job.submission(),job.password());
                // 세션 로그인은 요청 헤더·브라우저 세션(JSON)을 넘긴다
                if("SSO".equals(payload.path("loginMethod").asText()))payload.set("session",parse(secret));else payload.put("password",secret);
            }
            payload.put("jobId",job.id().toString());payload.put("claimToken",token.toString());
            payload.put("purpose",job.purpose());
            if("CRAWL".equals(job.purpose())){
                var resume=payload.putObject("resume");var pages=resume.putArray("pages");
                jdbc.query("SELECT page_index,screen_state::text,nav_transition::text FROM playwright_crawl_pages WHERE job_id=? ORDER BY page_index",rs->{var page=pages.addObject().put("pageIndex",rs.getInt(1));page.set("screenState",parse(rs.getString(2)));page.set("transition",parse(rs.getString(3)));},job.id());
                resume.put("pageCount",pages.size());resume.put("bytes",jdbc.queryForObject("SELECT screenshot_bytes FROM playwright_crawl_jobs WHERE job_id=?",Long.class,job.id()));
                var previous=jdbc.queryForObject("SELECT crawl_result::text FROM playwright_crawl_jobs WHERE job_id=?",String.class,job.id());
                if(previous!=null)resume.set("skipped",parse(previous).path("skipped"));
            }
            jdbc.update("UPDATE playwright_crawl_jobs SET status='RUNNING',claim_token=?,lease_expires_at=now()+interval '45 seconds',updated_at=now() WHERE job_id=?",token,job.id());
            return payload;
    }
    private record Pending(UUID id,UUID submission,long member,String digest,String snapshot,String password,String purpose) {
        @Override public String toString(){return "PendingCrawl[redacted]";}
    }
    public ObjectNode worker(UUID agent,JsonNode body) {
        UUID job; UUID token;
        try { job=UUID.fromString(body.path("jobId").asText()); token=UUID.fromString(body.path("claimToken").asText()); }
        catch(Exception invalid) { throw error(HttpStatus.BAD_REQUEST,"CRAWL_REQUEST_INVALID","작업 식별자를 확인해 주세요."); }
        String requested=body.path("event").asText();
        if("review".equals(requested)||"review-result".equals(requested)) return review(agent,job,token,requested,body);
        return tx.execute(status->{
            var rows=jdbc.query("SELECT setup_snapshot::text,page_count,screenshot_bytes,purpose FROM playwright_crawl_jobs WHERE job_id=? AND agent_id IS NOT DISTINCT FROM ?::uuid AND claim_token=? AND status='RUNNING' AND lease_expires_at>now() FOR UPDATE",
                    (rs,n)->new Active(parse(rs.getString(1)),rs.getInt(2),rs.getLong(3),rs.getString(4)),job,agent,token);
            if(rows.isEmpty()) throw error(HttpStatus.CONFLICT,"CRAWL_LEASE_LOST","수집이 중단되었거나 실행 권한이 만료되었습니다.");
            Active active=rows.getFirst();
            String event=body.path("event").asText();
            if(!"CRAWL".equals(active.purpose())){
                JsonNode incomingTrace="complete".equals(event)?body.path("result").path("trace"):body.path("trace");
                ObjectNode clean=CheckTrace.clean(mapper,incomingTrace);
                if(clean!=null)jdbc.update("UPDATE playwright_crawl_jobs SET check_trace=?::jsonb WHERE job_id=?",json(clean),job);
            }
            if("page".equals(event)) {
                if(!"CRAWL".equals(active.purpose())) throw error(HttpStatus.BAD_REQUEST,"CRAWL_EVENT_INVALID","연결·로그인 테스트는 화면을 수집하지 않습니다.");
                storePage(job,active,body);
            }
            else if("complete".equals(event)) {
                if(!"CRAWL".equals(active.purpose())) {
                    JsonNode source=body.path("result");ObjectNode result=mapper.createObjectNode();
                    result.put("httpStatus",source.path("httpStatus").asInt()); result.put("elapsedMs",Math.max(0,Math.min(900000,source.path("elapsedMs").asInt())));
                    result.put("loginVerified","LOGIN".equals(active.purpose()) && source.path("loginVerified").asBoolean());
                    String finalUrl=CheckTrace.plainUrl(source.path("finalUrl").asText(""));
                    if(!finalUrl.isEmpty())result.put("finalUrl",finalUrl);
                    int http=result.path("httpStatus").asInt();
                    boolean verified="CONNECTION".equals(active.purpose()) ? http>=100 && http<=599 : result.path("loginVerified").asBoolean() && http>=200 && http<400;
                    String captured=null;
                    if(verified&&"LOGIN".equals(active.purpose())&&active.setup().path("captureSession").asBoolean()){
                        // 원격 PC에서 직접 로그인해 받은 세션: 암호화해 이 작업 행에 두고, 세션 로그인 설정이 있으면 바로 바꿔 넣는다
                        UUID owner=jdbc.queryForObject("SELECT submission_id FROM playwright_crawl_jobs WHERE job_id=?",UUID.class,job);
                        String session;
                        try{session=SessionSecret.normalize(mapper,json(source.path("session")));}catch(ProductDescriptionException invalid){session=null;}
                        if(session==null){verified=false;}
                        else{
                            captured=cipher.encrypt(owner,session);result.put("sessionCaptured",true);
                            String origin=CrawlAutomation.origin(active.setup().path("targetUrl").asText());
                            for(var row:jdbc.queryForList("SELECT target_url FROM playwright_crawl_setups WHERE submission_id=? AND login_method='SSO'",String.class,owner))
                                if(origin.equals(CrawlAutomation.origin(row)))jdbc.update("UPDATE playwright_crawl_setups SET password_ciphertext=?,updated_at=now() WHERE submission_id=?",captured,owner);
                        }
                    }
                    jdbc.update("UPDATE playwright_crawl_jobs SET status=?,error_code=?,check_result=?::jsonb,password_ciphertext=?,updated_at=now() WHERE job_id=?",
                            verified?"COMPLETED":"FAILED",verified?null:"LOGIN_NOT_CONFIRMED",json(result),captured,job);
                } else {
                String reason=body.path("stopReason").asText("DONE");
                if(!Set.of("DONE","PAGE_LIMIT","DEPTH_LIMIT","TIME_LIMIT","STORAGE_LIMIT").contains(reason)) reason="DONE";
                ObjectNode summary=mapper.createObjectNode();
                for(String field:List.of("incompleteCount","unresolvedCount","navigationFailureCount","noChangeCount","uniqueScreenCount"))
                    summary.put(field,Math.max(0,Math.min(500,body.path("result").path(field).asInt())));
                summary.put("coverageStatus", "DONE".equals(reason) && summary.path("incompleteCount").asInt()==0
                        && summary.path("navigationFailureCount").asInt()==0 && summary.path("noChangeCount").asInt()==0 && summary.path("unresolvedCount").asInt()==0 ? "COMPLETE" : "INCOMPLETE");
                var reviewed=cleanReviews(body.path("result"));
                if(reviewed!=null) summary.setAll(reviewed);
                var skipped=body.path("result").path("skipped");
                if(skipped.isArray() && skipped.size()<=500 && json(skipped).length()<200_000) summary.set("skipped",skipped);
                var language=body.path("result").path("collectionLanguage");
                if(Set.of("KOREAN_CONFIRMED","UNCONFIRMED","LEGACY_RESUME","RESUME_PRESERVED").contains(language.path("status").asText())) {
                    var clean=summary.putObject("collectionLanguage").put("requested","ko").put("status",language.path("status").asText());
                    clean.put("detected",Set.of("ko","en").contains(language.path("detected").asText())?language.path("detected").asText():"unknown");
                    clean.put("browserLocale",Set.of("ko-KR","en-US").contains(language.path("browserLocale").asText())?language.path("browserLocale").asText():"default");
                    clean.put("switched",language.path("switched").asBoolean());
                }
                jdbc.update("UPDATE playwright_crawl_jobs SET status=?,error_code=?,stop_reason=?,crawl_result=COALESCE(crawl_result,'{}'::jsonb)||?::jsonb,password_ciphertext=NULL,updated_at=now() WHERE job_id=?",
                        active.count()>0?"COMPLETED":"FAILED",active.count()>0?null:"NO_PAGES_CAPTURED",reason,json(summary),job);
                }
            } else if("failed".equals(event)) {
                String code=body.path("errorCode").asText();
                // 다른 사이트로 넘어가 막혔으면 그 사이트 이름(호스트)만 남긴다(예: vercel.com 로그인, 회사 SSO)
                String host=body.path("blockedHost").asText("");
                ObjectNode detail=host.matches("[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?")?mapper.createObjectNode().put("blockedHost",host.toLowerCase(java.util.Locale.ROOT)):null;
                // 화면 수집 중 로그인 실패: 로그인 요청 응답 코드·결과·걸린 시간만 남긴다(주소는 경로만)
                var login=body.path("login");
                if(login.isObject()&&Set.of("REJECTED","NO_LOGIN_RESPONSE","STILL_LOGIN_PAGE","NOT_CONFIRMED").contains(login.path("outcome").asText())){
                    if(detail==null)detail=mapper.createObjectNode();
                    var clean=detail.putObject("login").put("outcome",login.path("outcome").asText())
                        .put("authStatus",Math.max(0,Math.min(599,login.path("authStatus").asInt())))
                        .put("elapsedMs",Math.max(0,Math.min(600000,login.path("elapsedMs").asInt())));
                    String path=login.path("path").asText("");
                    if(path.matches("/[A-Za-z0-9._~%/@:+-]{0,199}"))clean.put("path",path);
                }
                jdbc.update("UPDATE playwright_crawl_jobs SET status='FAILED',error_code=?,check_result=COALESCE(?::jsonb,check_result),password_ciphertext=NULL,updated_at=now() WHERE job_id=?",FAILURES.contains(code)?code:"CRAWL_FAILED",detail==null?null:json(detail),job);
            } else if(!"heartbeat".equals(event)) throw error(HttpStatus.BAD_REQUEST,"CRAWL_EVENT_INVALID","지원하지 않는 수집 이벤트입니다.");
            var incoming=body.path("progress");
            if(incoming.isObject()&&Set.of("CONNECTING","LOGIN","LANGUAGE","DISCOVERING","NAVIGATING","LOADING","CAPTURING").contains(incoming.path("stage").asText())){
                var progress=mapper.createObjectNode().put("stage",incoming.path("stage").asText()).put("current",incoming.path("current").asText().substring(0,Math.min(500,incoming.path("current").asText().length()))).put("remaining",Math.max(0,Math.min(5000,incoming.path("remaining").asInt())));
                jdbc.update("UPDATE playwright_crawl_jobs SET crawl_result=COALESCE(crawl_result,'{}'::jsonb)||jsonb_build_object('progress',?::jsonb) WHERE job_id=? AND status='RUNNING'",json(progress),job);
            }
            jdbc.update("UPDATE playwright_crawl_jobs SET lease_expires_at=now()+interval '45 seconds',updated_at=now() WHERE job_id=? AND status='RUNNING'",job);
            if(agent!=null) seen(agent);
            return mapper.createObjectNode().put("accepted",true);
        });
    }
    private record Active(JsonNode setup,int count,long bytes,String purpose) { }
    private static String limit(String value,int max){return value.length()>max?value.substring(0,max):value;}
    /** 수집이 끝날 때 남기는 검토 기록: 항목별 판정과 사용량만, 화면 이미지는 남기지 않는다. */
    ObjectNode cleanReviews(JsonNode result){
        ObjectNode out=mapper.createObjectNode();
        var items=result.path("reviews");
        if(items.isArray()&&!items.isEmpty()){
            var list=out.putArray("reviews");
            for(JsonNode item:items){
                if(list.size()>=50)break;
                String verdict=item.path("verdict").asText(), by=item.path("by").asText(), kind=item.path("kind").asText();
                if(!REVIEW_VERDICTS.contains(verdict)||!REVIEWERS.contains(by)||!REVIEW_KINDS.contains(kind))continue;
                var clean=list.addObject().put("by",by).put("verdict",verdict).put("kind",kind).put("reason",limit(item.path("reason").asText(""),400));
                if(item.path("model").asText("").matches(REVIEW_MODEL))clean.put("model",item.path("model").asText());
                if(Set.of("RESOLVED","STILL_FAILING").contains(item.path("retryResult").asText()))clean.put("retryResult",item.path("retryResult").asText());
                copyInstructions(item,clean);
                var path=clean.putArray("path");
                for(JsonNode label:item.path("path"))if(label.isTextual()&&path.size()<12)path.add(limit(label.asText(),160));
            }
        }
        if(result.path("reviewKnowledge").asBoolean(false))out.put("reviewKnowledge",true);
        var usage=result.path("reviewUsage");
        if(usage.isObject()){var clean=out.putObject("reviewUsage");for(String field:List.of("input","cacheRead","cacheWrite","output"))clean.put(field,Math.max(0,Math.min(10_000_000,usage.path(field).asInt())));}
        String failure=result.path("reviewError").asText("");
        if(failure.matches("[A-Z][A-Z0-9_]{2,59}"))out.put("reviewError",failure);
        // Items the crawler sent for review but got no LLM answer for: kept as "LLM 미검증".
        int unreviewed=result.path("unreviewedCount").asInt(0);
        if(unreviewed>0)out.put("unreviewedCount",Math.min(20,unreviewed));
        return out.isEmpty()?null:out;
    }
    private void copyNames(JsonNode from,ObjectNode to,String field){
        if(!from.path(field).isArray()||from.path(field).isEmpty())return;
        var names=to.putArray(field);
        for(JsonNode name:from.path(field))if(name.isTextual()&&names.size()<3)names.add(limit(name.asText(),160));
    }
    /** 재시도 지시(정해진 다섯 가지)만 옮긴다. */
    private void copyOrders(JsonNode from,ObjectNode to){
        to.put("waitSeconds",Math.max(0,Math.min(30,from.path("waitSeconds").asInt())));
        for(String field:List.of("fromOtherScreen","openLink","ignoreLoading"))to.put(field,from.path(field).asBoolean(false));
        copyNames(from,to,"openFirst");
    }
    /** LLM 의 지시와 수집기가 실제로 한 일(펼친 메뉴, 찾지 못한 메뉴, 링크로 열기, 로딩 표시 무시). */
    void copyInstructions(JsonNode from,ObjectNode to){
        if(from.path("instructions").isObject())copyOrders(from.path("instructions"),to.putObject("instructions"));
        copyNames(from,to,"opened"); copyNames(from,to,"notOpened");
        for(String field:List.of("linkOpened","loadingIgnored"))if(from.path(field).asBoolean(false))to.put(field,true);
    }
    /** review: 이상 항목을 받아 LLM 검토를 뒤에서 시작한다. review-result: 끝났으면 판정을 돌려준다. */
    private ObjectNode review(UUID agent,UUID job,UUID token,String event,JsonNode body){
        var rows=jdbc.queryForList("SELECT purpose FROM playwright_crawl_jobs WHERE job_id=? AND agent_id IS NOT DISTINCT FROM ?::uuid AND claim_token=? AND status='RUNNING' AND lease_expires_at>now()",String.class,job,agent,token);
        if(rows.isEmpty()) throw error(HttpStatus.CONFLICT,"CRAWL_LEASE_LOST","수집이 중단되었거나 실행 권한이 만료되었습니다.");
        if(!"CRAWL".equals(rows.getFirst())) throw error(HttpStatus.BAD_REQUEST,"CRAWL_EVENT_INVALID","화면 수집에서만 검토를 요청할 수 있습니다.");
        if("review".equals(event)){
            var items=body.path("items");
            if(!items.isArray()||items.isEmpty()||items.size()>20) throw error(HttpStatus.BAD_REQUEST,"CRAWL_EVENT_INVALID","검토 항목이 올바르지 않습니다.");
            if(!reviewConfigured()) return mapper.createObjectNode().put("reviewing",false).put("error","REVIEW_NOT_CONFIGURED");
            // A local model that is not in memory would take minutes to load: skip at once and keep the items as "LLM 미검증".
            JsonNode ready=reviewService("GET","/crawl-reviews/readiness");
            String skip=ready==null?"":ready.path("skipCode").asText("");
            if(ready!=null&&!ready.path("ready").asBoolean(true)&&skip.matches("[A-Z][A-Z0-9_]{2,59}"))
                return mapper.createObjectNode().put("reviewing",false).put("error",skip);
            int wait=ready==null?DEFAULT_REVIEW_WAIT:Math.max(60,Math.min(870,ready.path("waitSeconds").asInt(DEFAULT_REVIEW_WAIT)));
            var payload=mapper.createObjectNode().put("product",limit(body.path("product").asText(""),200));
            jdbc.queryForList("SELECT submission_id FROM playwright_crawl_jobs WHERE job_id=?",UUID.class,job).stream().findFirst()
                .flatMap(knowledge::prefixText).ifPresent(text->payload.put("knowledge",text));
            payload.set("items",items);
            reviews.put(job,CompletableFuture.supplyAsync(()->callReview(payload,wait),reviewer));
            return mapper.createObjectNode().put("reviewing",true).put("waitSeconds",wait+10);
        }
        var pending=reviews.get(job);
        if(pending==null) return mapper.createObjectNode().put("done",true).put("error","REVIEW_NOT_FOUND");
        if(!pending.isDone()) return mapper.createObjectNode().put("done",false);
        reviews.remove(job);
        return pending.join();
    }
    private boolean reviewConfigured(){
        try{URI uri=URI.create(reviewEndpoint);return !reviewToken.isBlank()&&"http".equals(uri.getScheme())&&Set.of("manual-review-service","localhost","127.0.0.1").contains(uri.getHost());}
        catch(Exception invalid){return false;}
    }
    static final int DEFAULT_REVIEW_WAIT=170;
    /** 수집 전 화면 안내: 검토 모델이 지금 답할 수 있는가. 검토 서비스가 답하지 않으면 UNREACHABLE. */
    public ObjectNode reviewReadiness(UUID submission,long member){
        owner(submission,member);
        return readinessView(reviewConfigured()?reviewService("GET","/crawl-reviews/readiness"):null);
    }
    /** 사용자가 누르면 로컬 검토 모델을 뒤에서 메모리에 올린다. 진행은 reviewReadiness 로 본다. */
    public ObjectNode warmReviewModel(UUID submission,long member){
        owner(submission,member);
        return readinessView(reviewConfigured()?reviewService("POST","/crawl-reviews/warmup"):null);
    }
    private ObjectNode readinessView(JsonNode answer){
        var out=mapper.createObjectNode();
        if(answer==null||!answer.path("state").isTextual())
            return out.put("state","SERVICE_UNREACHABLE").put("ready",false).put("skipCode","REVIEW_UNAVAILABLE");
        for(String field:List.of("provider","model","state","skipCode","lastError"))
            if(answer.path(field).isTextual())out.put(field,limit(answer.path(field).asText(),80));
        out.put("ready",answer.path("ready").asBoolean(false)).put("paid",answer.path("paid").asBoolean(true))
            .put("vision",answer.path("vision").asBoolean(false)).put("waitSeconds",answer.path("waitSeconds").asInt(DEFAULT_REVIEW_WAIT));
        if(answer.has("loadingSeconds"))out.put("loadingSeconds",Math.max(0,answer.path("loadingSeconds").asInt()));
        return out;
    }
    private JsonNode reviewService(String method,String path){
        try{
            var request=HttpRequest.newBuilder(URI.create(reviewEndpoint+path)).header("X-Internal-Token",reviewToken).timeout(Duration.ofSeconds(8));
            var response=http.send(("POST".equals(method)?request.POST(HttpRequest.BodyPublishers.noBody()):request.GET()).build(),HttpResponse.BodyHandlers.ofString());
            return response.statusCode()==200?mapper.readTree(response.body()):null;
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();return null;}
        catch(Exception failure){return null;}
    }
    private ObjectNode callReview(ObjectNode payload,int waitSeconds){
        var out=mapper.createObjectNode().put("done",true);
        try{
            var response=http.send(HttpRequest.newBuilder(URI.create(reviewEndpoint+"/crawl-reviews")).header("X-Internal-Token",reviewToken)
                .header("Content-Type","application/json").timeout(Duration.ofSeconds(waitSeconds)).POST(HttpRequest.BodyPublishers.ofString(json(payload))).build(),
                HttpResponse.BodyHandlers.ofString());
            JsonNode answer=mapper.readTree(response.body());
            if(response.statusCode()!=200){
                String code=answer.path("detail").asText("");
                return out.put("error",code.matches("[A-Z][A-Z0-9_]{2,59}")?code:"REVIEW_HTTP_"+response.statusCode());
            }
            var verdicts=out.putArray("verdicts");
            for(JsonNode item:answer.path("verdicts")){
                if(!REVIEW_VERDICTS.contains(item.path("verdict").asText())||verdicts.size()>=20)continue;
                copyOrders(item,verdicts.addObject().put("id",limit(item.path("id").asText(""),40)).put("verdict",item.path("verdict").asText())
                    .put("reason",limit(item.path("reason").asText(""),400)));
            }
            if(answer.path("usage").isObject())out.set("usage",answer.path("usage"));
            if(answer.path("knowledge").asBoolean(false))out.put("knowledge",true);
            if(answer.path("model").asText("").matches(REVIEW_MODEL))out.put("model",answer.path("model").asText());
            return out;
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();return out.put("error","REVIEW_UNAVAILABLE");}
        catch(Exception failure){return out.put("error","REVIEW_UNAVAILABLE");}
    }
    private JsonNode resumeIdentity(JsonNode setup){var value=setup.deepCopy();var result=mapper.createObjectNode();result.set("targetUrl",value.path("targetUrl"));result.set("loginMethod",value.path("loginMethod"));var config=(ObjectNode)value.path("automation");config.remove(List.of("maxPages","maxDepth","maxDurationSeconds","pageLoadTimeoutSeconds"));result.set("automation",config);return result;}
    private long elapsed(JsonNode job){try{var result=job.path("crawlResult");var start=Instant.parse(result.path("segmentStartedAt").asText(job.path("createdAt").asText()));var end=Set.of("QUEUED","RUNNING").contains(job.path("status").asText())?Instant.now():Instant.parse(job.path("updatedAt").asText());return result.path("elapsedMs").asLong()+Math.max(0,java.time.Duration.between(start,end).toMillis());}catch(Exception ignored){return 0;}}
    private void storePage(UUID job,Active active,JsonNode body) {
        int index=body.path("pageIndex").asInt(-1);
        if(index<active.count() && index>=0) return; // Retry after a lost acknowledgement.
        JsonNode config=active.setup().path("automation");
        if(index!=active.count() || index>=config.path("maxPages").asInt(100)) throw error(HttpStatus.CONFLICT,"CRAWL_PAGE_LIMIT","수집 화면 순서 또는 한도를 초과했습니다.");
        String url=body.path("url").asText();
        if(!permitted(active.setup(),url)) throw error(HttpStatus.BAD_REQUEST,"CRAWL_SCOPE_INVALID","허용 범위 밖의 수집 결과입니다.");
        byte[] image;
        try { image=Base64.getDecoder().decode(body.path("screenshot").asText()); }
        catch(Exception invalid) { throw error(HttpStatus.BAD_REQUEST,"CRAWL_PAGE_INVALID","스크린샷 형식이 올바르지 않습니다."); }
        String title=body.path("title").asText(), text=body.path("bodyText").asText();
        JsonNode elements=body.path("elements"), links=body.path("links");
        JsonNode navigation=body.has("navigation")?body.get("navigation"):mapper.createArrayNode();
        if(!navigation.isArray() || navigation.size()>500 || json(navigation).length()>500_000)
            throw error(HttpStatus.BAD_REQUEST,"CRAWL_PAGE_INVALID","메뉴 수집 결과의 크기 또는 형식이 올바르지 않습니다.");
        for(JsonNode item:navigation) {
            JsonNode path=item.path("path");
            if(!path.isArray() || path.isEmpty() || path.size()>12
                    || !Set.of("LINK","GROUP","TAB","BUTTON").contains(item.path("kind").asText())
                    || !permitted(active.setup(),item.path("frameUrl").asText())
                    || (!item.path("url").asText().isEmpty() && !permitted(active.setup(),item.path("url").asText())))
                throw error(HttpStatus.BAD_REQUEST,"CRAWL_PAGE_INVALID","메뉴 경로 또는 대상 URL이 올바르지 않습니다.");
            for(JsonNode label:path) if(!label.isTextual() || label.asText().isBlank() || label.asText().length()>160)
                throw error(HttpStatus.BAD_REQUEST,"CRAWL_PAGE_INVALID","메뉴 이름이 올바르지 않습니다.");
        }
        if(image.length<3 || image.length>2*1024*1024 || image[0]!=(byte)0xff || image[1]!=(byte)0xd8
                || title.length()>300 || text.length()>32_000 || !elements.isArray() || elements.size()>500
                || !links.isArray() || links.size()>500 || json(elements).length()>200_000 || json(links).length()>200_000)
            throw error(HttpStatus.BAD_REQUEST,"CRAWL_PAGE_INVALID","수집 결과의 크기 또는 형식이 올바르지 않습니다.");
        if(active.bytes()+image.length>64L*1024*1024) throw error(HttpStatus.CONFLICT,"CRAWL_STORAGE_LIMIT","작업당 화면 저장 한도 64 MiB를 초과했습니다.");
        JsonNode screen=body.has("screenState")?body.get("screenState"):mapper.createObjectNode();
        JsonNode transition=body.has("transition")?body.get("transition"):mapper.createObjectNode();
        if(transition instanceof ObjectNode node&&node.has("review")){
            JsonNode review=node.path("review");
            if(review.isObject()&&REVIEW_VERDICTS.contains(review.path("verdict").asText())&&Set.of("LLM","CLAUDE").contains(review.path("by").asText())){
                var clean=mapper.createObjectNode().put("by",review.path("by").asText()).put("verdict",review.path("verdict").asText()).put("reason",limit(review.path("reason").asText(""),400));
                if(review.path("model").asText("").matches(REVIEW_MODEL))clean.put("model",review.path("model").asText());
                if(Set.of("RESOLVED","STILL_FAILING").contains(review.path("retryResult").asText()))clean.put("retryResult",review.path("retryResult").asText());
                copyInstructions(review,clean);
                node.set("review",clean);
            } else node.remove("review");
        }
        if(!screen.isObject() || !transition.isObject() || json(screen).length()>100_000 || json(transition).length()>30_000
                || (!screen.isEmpty() && (!screen.path("screenKey").asText().matches("[a-f0-9]{64}")
                    || !Set.of("READY","LOAD_TIMEOUT").contains(screen.path("readiness").asText())))
                || (!transition.isEmpty() && (!Set.of("CONFIRMED","NO_STATE_CHANGE","LOAD_TIMEOUT").contains(transition.path("outcome").asText())
                    || !transition.path("menuKey").asText().matches("(?:[a-f0-9]{64})?"))))
            throw error(HttpStatus.BAD_REQUEST,"CRAWL_PAGE_INVALID","화면 상태 또는 메뉴 이동 근거가 올바르지 않습니다.");
        jdbc.update("INSERT INTO playwright_crawl_pages(job_id,page_index,url,title,body_text,elements,links,screenshot,navigation,screen_state,nav_transition) VALUES (?,?,?,?,?,?::jsonb,?::jsonb,?,?::jsonb,?::jsonb,?::jsonb)",
                job,index,url,title,text,json(elements),json(links),image,json(navigation),json(screen),json(transition));
        jdbc.update("UPDATE playwright_crawl_jobs SET page_count=page_count+1,screenshot_bytes=screenshot_bytes+? WHERE job_id=?",image.length,job);
    }
    static boolean permitted(JsonNode setup,String value) {
        try {
            URI uri=URI.create(value);
            if(value.length()>2048 || uri.getUserInfo()!=null || uri.getRawQuery()!=null) return false;
            String origin=CrawlAutomation.origin(uri.getScheme()+"://"+uri.getRawAuthority());
            JsonNode config=setup.path("automation");
            boolean allowed=origin.equals(CrawlAutomation.origin(setup.path("targetUrl").asText()));
            for(JsonNode extra:config.path("allowedOrigins")) allowed|=origin.equals(CrawlAutomation.origin(extra.asText()));
            if(!allowed) return false;
            String path=uri.getRawPath()==null || uri.getRawPath().isEmpty()?"/":uri.getRawPath();
            for(JsonNode pattern:config.path("excludePaths")) if(glob(pattern.asText(),path)) return false;
            if(config.path("includePaths").isEmpty()) return true;
            for(JsonNode pattern:config.path("includePaths")) if(glob(pattern.asText(),path)) return true;
            return false;
        } catch(Exception invalid) { return false; }
    }
    private static boolean glob(String pattern,String path) {
        return path.matches(java.util.Arrays.stream(pattern.split("\\*",-1)).map(java.util.regex.Pattern::quote).collect(java.util.stream.Collectors.joining(".*")));
    }
    private String json(Object value) { try {return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException("Invalid crawl data");} }
    private JsonNode parse(String value) { try {return mapper.readTree(value);}catch(Exception e){throw new IllegalStateException("Invalid stored crawl data");} }
}
