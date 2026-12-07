package com.autotest.test_management_service.application.service;

import com.autotest.common_lib.exception.*;
import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.autotest.test_management_service.application.testcase.FunctionalMenuService;
import com.autotest.test_management_service.application.testcase.TestExecutionService;
import com.autotest.test_management_service.domain.submission.*;
import com.autotest.test_management_service.exception.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ManualReviewService {
    private static final Logger logger=LoggerFactory.getLogger(ManualReviewService.class);
    private static final int MAX_BYTES=50*1024*1024;
    /** 중단 확인을 받지 못한 PAUSING 작업을 이 시간이 지나면 포기한다. 작업 1개가 전체 매뉴얼 검토를 막지 않게 한다 */
    static final Duration STOP_GIVE_UP=Duration.ofMinutes(15);
    /** 검토 서비스 중단 요청 결과. 연결 자체가 안 되면 그쪽에서 처리 중인 작업도 없다 */
    enum Stop { STOPPED, UNREACHABLE, UNCONFIRMED }
    private static final String META="job_id,manual_file_id,filename,status,created_at,updated_at,as_of,error_code,attempt,total_pages,current_page,completed_pages,stage,processor_version,elapsed_ms,attempt_started_at,finished_at";
    /** 통합 검토(options 가 있는 작업): Claude 단계의 결과가 output.claude 로 저장되기 전까지 '대기 중'이다. 일시정지·실패 뒤에도 이어갈 수 있다 */
    private static final String CLAUDE_PENDING="(options IS NOT NULL AND output->'claude' IS NULL) AS claude_pending";
    static final List<String> CHECKS=List.of("TYPO","EOL","DOC_CONTENT","DOC_DOC","DOC_MENU","DOC_EXECUTION");
    static final List<String> DEFAULT_CHECKS=List.of("TYPO","EOL","DOC_CONTENT","DOC_DOC");
    private static final Set<String> CLAUDE_CHECKS=Set.of("TYPO","DOC_CONTENT","DOC_MENU","DOC_EXECUTION");
    /** Claude 배치 대기 상한과 상태 조회 간격 */
    static final Duration CLAUDE_LIMIT=Duration.ofHours(26);
    static final Duration CLAUDE_POLL=Duration.ofSeconds(30);
    /** 시험 세트 요약 대기 상한과 확인 간격. 테스트에서 줄일 수 있게 패키지에 연다 */
    static Duration SUMMARY_LIMIT=Duration.ofMinutes(60);
    static Duration SUMMARY_POLL=Duration.ofSeconds(10);
    /** 요약이 필요한 검사(Claude 맥락·문서 간 후보). EOL 만 고르면 요약을 확인하지도 만들지도 않는다 */
    private static final Set<String> SUMMARY_CHECKS=Set.of("TYPO","DOC_CONTENT","DOC_DOC","DOC_MENU","DOC_EXECUTION");
    private static final java.util.regex.Pattern SAFE_ID=java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final java.util.regex.Pattern CODE=java.util.regex.Pattern.compile("[A-Z][A-Z0-9_]{0,79}");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SubmissionRepository submissions;
    private final SubmissionPersistenceService persistence;
    private final FileStoragePort storage;
    private final TransactionTemplate tx;
    private final TestSetSummaryService summaries;
    private final FunctionalMenuService menus;
    private final TestExecutionService executions;
    private final String endpoint,token;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final HttpClient http=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private record Input(UUID job,byte[] bytes,LocalDate asOf,int attempt) {}
    private record State(UUID file,String hash,String status,int attempt,LocalDate asOf,String processor,int total,int completed,String error,boolean claudePending) {}
    /** options 가 있는 작업의 설정과 Claude 배치 상태. options 가 없는 예전 작업이면 null */
    private record Review(UUID submission,long member,ObjectNode options,String batch,String fingerprint) {}
    private record ClaudeEnd(String status,String error) {}
    private static class ProcessingFailure extends RuntimeException {
        final String code;
        ProcessingFailure(String code){this.code=code;}
    }

    public ManualReviewService(JdbcTemplate jdbc,ObjectMapper mapper,SubmissionRepository submissions,
            SubmissionPersistenceService persistence,FileStoragePort storage,PlatformTransactionManager manager,
            TestSetSummaryService summaries,FunctionalMenuService menus,TestExecutionService executions,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}")String endpoint,
            @Value("${product-description.internal-token:}")String token) {
        this.jdbc=jdbc;this.mapper=mapper;this.submissions=submissions;this.persistence=persistence;
        this.storage=storage;this.tx=new TransactionTemplate(manager);this.summaries=summaries;this.menus=menus;this.executions=executions;
        this.endpoint=endpoint;this.token=token;
    }
    @jakarta.annotation.PreDestroy public void close(){worker.shutdownNow();}
    @EventListener(ApplicationReadyEvent.class) public void recover(){
        var pending=jdbc.query("SELECT job_id,attempt,as_of FROM manual_review_jobs WHERE status IN ('RUNNING','PAUSING')",
            (rs,n)->new Input(rs.getObject(1,UUID.class),null,rs.getDate(3).toLocalDate(),rs.getInt(2)));
        for(var in:pending){
            if(stopRemote(in))terminal(in,"INTERRUPTED","SERVER_RESTARTED");
            else pausing(in,"STOP_NOT_CONFIRMED");
        }
    }
    private void owner(UUID id,long member){
        var submission=submissions.findById(SubmissionId.of(id)).orElseThrow(()->new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
        if(submission.memberId().value()!=member)throw new CommonException(CommonErrorCode.ACCESS_DENIED);
    }
    private SubmittedDocument manual(UUID id){
        return persistence.findDocumentsBySubmissionId(SubmissionId.of(id)).stream().filter(doc->doc.role()==SubmissionType.MANUAL).findFirst().orElse(null);
    }
    static void validateManual(SubmittedDocument document){
        if(document==null||document.status()!=SubmissionStatus.PARSED)throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_DOCUMENT_REQUIRED);
        if(document.format()!=FileFormat.PDF)throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_PDF_REQUIRED);
    }
    private void configured(){
        URI uri=URI.create(endpoint);
        if(token.isBlank()||!"http".equals(uri.getScheme())||!Set.of("manual-review-service","localhost","127.0.0.1").contains(uri.getHost()))
            throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_UNAVAILABLE);
    }
    private JsonNode parse(String json){try{return mapper.readTree(json);}catch(Exception e){throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");}}
    private byte[] bytes(SubmittedDocument doc){
        try(var input=storage.load(doc.storedPath())){
            byte[] value=input.readNBytes(MAX_BYTES+1);
            if(value.length>MAX_BYTES||value.length<5||!new String(value,0,5,StandardCharsets.US_ASCII).equals("%PDF-"))
                throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_PDF_REQUIRED);
            return value;
        }catch(java.io.IOException e){throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_UNAVAILABLE);}
    }
    private String hash(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception e){throw new IllegalStateException(e);}}
    private State state(UUID id,long member,UUID job,boolean lock){
        var rows=jdbc.query("SELECT *,"+CLAUDE_PENDING+" FROM manual_review_jobs WHERE job_id=? AND submission_id=? AND member_id=?"+(lock?" FOR UPDATE":""),
            (rs,n)->new State(rs.getObject("manual_file_id",UUID.class),rs.getString("document_hash"),rs.getString("status"),rs.getInt("attempt"),
                rs.getDate("as_of").toLocalDate(),rs.getString("processor_version"),rs.getInt("total_pages"),rs.getInt("completed_pages"),rs.getString("error_code"),
                rs.getBoolean("claude_pending")),job,id,member);
        if(rows.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
        return rows.getFirst();
    }
    private boolean resumable(String status,String processor,int total,int complete,String error,boolean claudePending){
        boolean pages=(Set.of("PAUSED","INTERRUPTED","FAILED").contains(status)||("PARTIAL".equals(status)&&processor!=null))&&(total==0||complete<total);
        boolean claude=claudePending&&Set.of("PAUSED","INTERRUPTED","FAILED").contains(status);
        return (pages||claude)&&!Set.of("INPUT_CHANGED","CONTEXT_CHANGED","RESULT_TOO_LARGE","TEXT_TOO_LARGE","FINGERPRINT_CHANGED","CLAUDE_BATCH_TIMEOUT").contains(error==null?"":error);
    }
    private ObjectNode row(java.sql.ResultSet rs)throws java.sql.SQLException{
        String status=rs.getString("status");
        long elapsed=rs.getLong("elapsed_ms");
        var started=rs.getTimestamp("attempt_started_at");
        if(started!=null&&Set.of("RUNNING","PAUSING").contains(status))elapsed+=Math.max(0,Duration.between(started.toInstant(),Instant.now()).toMillis());
        var value=mapper.createObjectNode().put("jobId",rs.getString("job_id")).put("manualFileId",rs.getString("manual_file_id"))
            .put("filename",rs.getString("filename")).put("status",status).put("attempt",rs.getInt("attempt"))
            .put("createdAt",rs.getTimestamp("created_at").toInstant().toString()).put("updatedAt",rs.getTimestamp("updated_at").toInstant().toString())
            .put("asOf",rs.getString("as_of")).put("errorCode",rs.getString("error_code"));
        value.putObject("progress").put("totalPages",rs.getInt("total_pages")).put("currentPage",rs.getInt("current_page"))
            .put("completedPages",rs.getInt("completed_pages")).put("stage",rs.getString("stage")).put("elapsedMs",elapsed);
        value.put("resumable",resumable(status,rs.getString("processor_version"),rs.getInt("total_pages"),rs.getInt("completed_pages"),rs.getString("error_code"),rs.getBoolean("claude_pending")));
        return value;
    }
    /**
     * 검토 서비스는 한 번에 한 문서만 처리한다(manual_review_one_active, 전체 공용). 그래서 막혔을 때 무엇이 막고 있는지,
     * 언제 풀리는지 알려 준다. 다른 사용자의 작업이면 문서 이름·문서 세트는 숨기고 진행 상태만 준다.
     */
    Map<String,Object> blocker(long member){
        var rows=jdbc.query("""
            SELECT job_id,submission_id,member_id,filename,status,stage,current_page,total_pages,
                   COALESCE(attempt_started_at,created_at) started,updated_at,updated_at+make_interval(secs=>?) release_at
            FROM manual_review_jobs WHERE status IN ('RUNNING','PAUSING') ORDER BY created_at LIMIT 1
            """,(rs,n)->{
            var value=new LinkedHashMap<String,Object>();
            boolean mine=rs.getLong("member_id")==member;
            value.put("activeJobMine",mine);
            if(mine){value.put("activeJobId",rs.getString("job_id"));value.put("activeSubmissionId",rs.getString("submission_id"));value.put("activeFilename",rs.getString("filename"));}
            value.put("activeStatus",rs.getString("status"));value.put("activeStage",rs.getString("stage"));
            value.put("activeCurrentPage",rs.getInt("current_page"));value.put("activeTotalPages",rs.getInt("total_pages"));
            value.put("activeStartedAt",rs.getTimestamp("started").toInstant().toString());
            value.put("activeUpdatedAt",rs.getTimestamp("updated_at").toInstant().toString());
            // PAUSING 은 중단 확인이 늦어도 이 시각에는 자동 정리된다(reclaimStalePausing)
            if("PAUSING".equals(rs.getString("status")))value.put("activeReleaseAt",rs.getTimestamp("release_at").toInstant().toString());
            return (Map<String,Object>)value;
        },STOP_GIVE_UP.toSeconds());
        return rows.isEmpty()?null:rows.getFirst();
    }
    private TestManagementException busy(long member){
        var details=blocker(member);
        return details==null?new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_BUSY):new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_BUSY,details);
    }
    public ObjectNode get(UUID id,long member,UUID selected){
        owner(id,member);
        var history=jdbc.query("SELECT "+META+","+CLAUDE_PENDING+" FROM manual_review_jobs WHERE submission_id=? AND member_id=? ORDER BY CASE WHEN status IN ('RUNNING','PAUSING') THEN 0 ELSE 1 END,updated_at DESC,created_at DESC LIMIT 20",(rs,n)->row(rs),id,member);
        var view=mapper.createObjectNode();view.set("history",mapper.valueToTree(history));view.putNull("job");
        var doc=manual(id);if(doc!=null)view.put("currentManualFileId",doc.fileId().toString());
        // 이 문서 세트 밖의 작업이 검토 서비스를 쓰고 있으면 시작 전에 미리 알린다(시작 버튼을 눌러야 알게 되지 않도록)
        var other=blocker(member);
        if(other!=null&&!id.toString().equals(other.get("activeSubmissionId")))view.set("activeElsewhere",mapper.valueToTree(other));
        else view.putNull("activeElsewhere");
        UUID job=selected!=null?selected:history.isEmpty()?null:UUID.fromString(history.getFirst().path("jobId").asText());
        if(job!=null){
            var details=jdbc.query("SELECT *,"+CLAUDE_PENDING+" FROM manual_review_jobs WHERE job_id=? AND submission_id=? AND member_id=?",(rs,n)->{
                var value=row(rs);if(rs.getString("output")!=null)value.set("output",parse(rs.getString("output")));
                boolean stale=doc==null||!doc.fileId().toString().equals(value.path("manualFileId").asText());
                value.put("stale",stale);if(stale)value.put("resumable",false);return value;
            },job,id,member);
            if(details.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
            var checkpoints=jdbc.query("SELECT page_no,complete,updated_at FROM manual_review_pages WHERE job_id=? ORDER BY page_no",(rs,n)->mapper.createObjectNode()
                .put("page",rs.getInt(1)).put("complete",rs.getBoolean(2)).put("updatedAt",rs.getTimestamp(3).toInstant().toString()),job);
            details.getFirst().set("checkpoints",mapper.valueToTree(checkpoints));
            var decisions=mapper.createObjectNode();
            jdbc.query("SELECT candidate_id,decision,note,decided_at,targets::text,quality_characteristic,severity FROM manual_review_decisions WHERE job_id=? ORDER BY candidate_id",rs->{
                var decision=decisions.putObject(rs.getString(1)).put("decision",rs.getString(2)).put("note",rs.getString(3)).put("decidedAt",rs.getTimestamp(4).toInstant().toString());
                if(rs.getString(5)==null)decision.putNull("targets");else decision.set("targets",parse(rs.getString(5)));
                decision.put("qualityCharacteristic",rs.getString(6)).put("severity",rs.getString(7));
            },job);
            details.getFirst().set("decisions",decisions);
            view.set("job",details.getFirst());
        }
        return view;
    }
    private boolean hasCandidate(UUID job,String candidate){
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM manual_review_jobs j,jsonb_array_elements(COALESCE(j.output->'candidates','[]'::jsonb)) c WHERE j.job_id=? AND c->>'id'=?)",Boolean.class,job,candidate));
    }
    public ObjectNode decide(UUID id,long member,UUID job,String candidate,String decision,String note){
        return decide(id,member,job,candidate,decision,note,null,null,null);
    }
    /** 판정과 함께 기록하는 대상(targets)·품질 특성·심각도. DISMISSED 면 세 값은 저장하지 않는다(null) */
    public ObjectNode decide(UUID id,long member,UUID job,String candidate,String decision,String note,
            List<String> targets,String qualityCharacteristic,String severity){
        owner(id,member);
        state(id,member,job,false);
        if(!hasCandidate(job,candidate))throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
        if(!Set.of("CONFIRMED","DISMISSED").contains(decision==null?"":decision)||(note!=null&&note.length()>500))throw new CommonException(CommonErrorCode.INVALID_INPUT_VALUE);
        if(targets!=null&&(targets.size()>10||targets.stream().anyMatch(t->t==null||t.length()>200)))throw new CommonException(CommonErrorCode.INVALID_INPUT_VALUE);
        if(qualityCharacteristic!=null&&!QUALITY.contains(qualityCharacteristic))throw new CommonException(CommonErrorCode.INVALID_INPUT_VALUE);
        if(severity!=null&&!Set.of("H","M","L").contains(severity))throw new CommonException(CommonErrorCode.INVALID_INPUT_VALUE);
        boolean dismissed="DISMISSED".equals(decision);
        String targetJson=targets==null||dismissed?null:mapper.valueToTree(targets).toString();
        jdbc.update("""
            INSERT INTO manual_review_decisions(job_id,candidate_id,decision,note,targets,quality_characteristic,severity) VALUES(?,?,?,?,?::jsonb,?,?)
            ON CONFLICT(job_id,candidate_id) DO UPDATE SET decision=EXCLUDED.decision,note=EXCLUDED.note,targets=EXCLUDED.targets,
                quality_characteristic=EXCLUDED.quality_characteristic,severity=EXCLUDED.severity,decided_at=now()
            """,job,candidate,decision,note==null||note.isBlank()?null:note.strip(),targetJson,
            dismissed||qualityCharacteristic==null?null:qualityCharacteristic,dismissed||severity==null?null:severity);
        return get(id,member,job);
    }
    private static final List<String> QUALITY=List.of("FUNCTIONAL_SUITABILITY","PERFORMANCE_EFFICIENCY","COMPATIBILITY","USABILITY",
        "RELIABILITY","SECURITY","MAINTAINABILITY","PORTABILITY","GENERAL_REQUIREMENTS");
    public ObjectNode clearDecision(UUID id,long member,UUID job,String candidate){
        owner(id,member);
        state(id,member,job,false);
        jdbc.update("DELETE FROM manual_review_decisions WHERE job_id=? AND candidate_id=?",job,candidate);
        return get(id,member,job);
    }
    /** 예전 방식의 시작(검토 항목 설정 없음): 페이지 검토만 한다 */
    public synchronized ObjectNode start(UUID id,long member){return begin(id,member,false,null,null,null);}
    /** 통합 검토 시작. checks 가 없으면 기본 항목을 쓴다. 시험 세트 요약이 최신이어야 시작할 수 있다 */
    public synchronized ObjectNode start(UUID id,long member,List<String> checks,UUID menuJobId,UUID executionRunId){
        return begin(id,member,true,checks,menuJobId,executionRunId);
    }
    private ObjectNode begin(UUID id,long member,boolean review,List<String> checks,UUID menuJobId,UUID executionRunId){
        owner(id,member);configured();reclaimStalePausing();
        Input in=tx.execute(status->{
            submissions.findByIdForUpdate(SubmissionId.of(id)).orElseThrow(()->new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
            var doc=manual(id);validateManual(doc);byte[] pdf=bytes(doc);
            requireAvailable();
            // 실행 중인 작업이 있으면 근거 조건보다 먼저 알려 준다(멈출 대상을 안내하는 기존 응답 유지)
            if(review&&Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM manual_review_jobs WHERE status IN ('RUNNING','PAUSING'))",Boolean.class)))throw busy(member);
            ObjectNode options=review?options(id,member,checks,menuJobId,executionRunId):null;
            var job=UUID.randomUUID();var asOf=LocalDate.now(ZoneId.of("Asia/Seoul"));
            int inserted=jdbc.update("""
                INSERT INTO manual_review_jobs(job_id,submission_id,member_id,manual_file_id,filename,document_hash,status,as_of,attempt_started_at,stage,options)
                VALUES(?,?,?,?,?,?,'RUNNING',?,now(),'COUNTING',?::jsonb) ON CONFLICT DO NOTHING
                """,job,id,member,doc.fileId(),doc.originalFilename(),hash(pdf),asOf,options==null?null:options.toString());
            if(inserted==0)throw busy(member);
            return new Input(job,pdf,asOf,1);
        });
        worker.submit(()->analyze(in));return get(id,member,in.job());
    }
    /**
     * 검토 항목·근거 대상을 확정한다. 조건이 부족하면 409 로 막고, 통과한 선택(요약·수집·메뉴 revision·실행)을 options 에 남긴다.
     * 요약이 필요한데 최신 요약이 없으면 여기서 만들기만 시작하고, 완료되지 않았으면 summaryPending 만 남긴다(작업 진행 중에 기다린다).
     */
    private ObjectNode options(UUID id,long member,List<String> requested,UUID menuJobId,UUID executionRunId){
        var checks=new LinkedHashSet<>(requested==null?DEFAULT_CHECKS:requested);
        if(checks.isEmpty()||!CHECKS.containsAll(checks))throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_CHECKS_INVALID);
        var options=mapper.createObjectNode();
        var list=options.putArray("checks");checks.forEach(list::add);
        if(needsSummary(checks)){
            var fresh=summaries.fresh(id);
            if(fresh.isPresent())options.put("summaryId",fresh.get().summaryId().toString());
            else{
                var started=summaries.start(id,member).body();
                if("COMPLETED".equals(started.path("status").asText()))options.put("summaryId",started.path("summaryId").asText());
                else options.put("summaryPending",true);
            }
        }
        if(checks.contains("DOC_MENU")){
            // 화면 근거는 02 수집이 기본이다. 문서 지문은 보지 않는다(화면은 프로그램 쪽 사실)
            UUID crawl=latestCrawl(id,member);
            if(crawl==null)throw new TestManagementException(TestManagementErrorCode.DEFECT_REVIEW_CRAWL_REQUIRED);
            options.put("crawlJobId",crawl.toString());
            // 03 승인 메뉴는 선택 사항이다. 같은 수집을 쓴 승인 메뉴일 때만 메뉴 위치를 덧붙인다
            UUID menu=menuJobId!=null?menuJobId:latestApprovedMenu(id);
            var job=menu==null?null:menuJob(id,member,menu);
            boolean usable=job!=null&&"APPROVED".equals(job.path("status").asText())&&!job.path("stale").asBoolean()
                    &&!"MOCK".equals(job.path("generationMode").asText())&&!"PARTIAL".equals(job.path("output").path("completionStatus").asText())
                    &&job.hasNonNull("crawlJobId")&&crawl.toString().equals(job.path("crawlJobId").asText());
            // 시작 본문에서 메뉴를 직접 골랐다면 조건이 안 맞는 것을 알려 준다. 고르지 않았다면 조용히 메뉴 없이 간다
            if(menuJobId!=null&&!usable)throw new TestManagementException(TestManagementErrorCode.DEFECT_REVIEW_MENU_NOT_APPROVED);
            if(usable)options.put("menuJobId",menu.toString()).put("menuRevision",job.path("revision").asInt());
        }
        if(checks.contains("DOC_EXECUTION")){
            var run=executionRun(id,member,executionRunId);
            if(run==null||!Set.of("COMPLETED","PARTIAL").contains(run.path("status").asText())||gradedCount(run)==0)
                throw new TestManagementException(TestManagementErrorCode.EXECUTION_NOT_AVAILABLE);
            options.put("executionRunId",run.path("runId").asText());
        }
        return options;
    }
    private static boolean needsSummary(Collection<String> checks){
        return checks.stream().anyMatch(SUMMARY_CHECKS::contains);
    }
    /** 02 화면 수집 중 가장 최근 것: 이 제출·이 사용자의 완료된 CRAWL 작업이고 수집 페이지가 1건 이상인 것 */
    private UUID latestCrawl(UUID id,long member){
        var rows=jdbc.query("""
            SELECT j.job_id FROM playwright_crawl_jobs j
            WHERE j.submission_id=? AND j.member_id=? AND j.purpose='CRAWL' AND j.status='COMPLETED'
              AND EXISTS(SELECT 1 FROM playwright_crawl_pages p WHERE p.job_id=j.job_id)
            ORDER BY j.created_at DESC LIMIT 1
            """,(rs,n)->rs.getObject(1,UUID.class),id,member);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private boolean crawlCompleted(UUID id,long member,String crawl){
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM playwright_crawl_jobs WHERE job_id=? AND submission_id=? AND member_id=? AND purpose='CRAWL' AND status='COMPLETED')",
            Boolean.class,UUID.fromString(crawl),id,member));
    }
    private UUID latestApprovedMenu(UUID id){
        var rows=jdbc.query("SELECT job_id FROM functional_menu_jobs WHERE submission_id=? AND status='APPROVED' ORDER BY created_at DESC LIMIT 1",(rs,n)->rs.getObject(1,UUID.class),id);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private JsonNode menuJob(UUID id,long member,UUID job){
        try{return menus.status(id,member,job).path("job");}catch(ProductDescriptionException missing){return null;}
    }
    private JsonNode executionRun(UUID id,long member,UUID run){
        try{
            var value=executions.status(id,member,run).path("run");
            return value.isObject()?value:null;
        }catch(ProductDescriptionException missing){return null;}
    }
    /** 판정에 쓸 수 있는 실행 항목 수: 수행 완료이고 결과가 P/F/N/A 인 것 */
    private static int gradedCount(JsonNode run){
        int count=0;
        for(var item:run.path("snapshot").path("items"))if(graded(item))count++;
        return count;
    }
    private static boolean graded(JsonNode item){
        return "COMPLETED".equals(item.path("executionStatus").asText())&&item.path("result").isTextual()&&Set.of("P","F","N/A").contains(item.path("result").asText());
    }
    public synchronized ObjectNode resume(UUID id,long member,UUID job){
        owner(id,member);configured();reclaimStalePausing();
        Input in;
        try{in=tx.execute(status->{
            var saved=state(id,member,job,true);
            if(!resumable(saved.status(),saved.processor(),saved.total(),saved.completed(),saved.error(),saved.claudePending()))
                throw new CommonException(CommonErrorCode.STATE_CONFLICT);
            var doc=manual(id);validateManual(doc);
            if(!doc.fileId().equals(saved.file()))throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_INPUT_CHANGED);
            byte[] pdf=bytes(doc);
            if(!hash(pdf).equals(saved.hash()))throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_INPUT_CHANGED);
            requireAvailable();
            int updated=jdbc.update("""
                UPDATE manual_review_jobs SET status='RUNNING',attempt=attempt+1,stage='COUNTING',attempt_started_at=now(),finished_at=NULL,error_code=NULL,updated_at=now()
                WHERE job_id=? AND NOT EXISTS(SELECT 1 FROM manual_review_jobs WHERE status IN ('RUNNING','PAUSING') AND job_id<>?)
                """,job,job);
            if(updated!=1)throw busy(member);
            return new Input(job,pdf,saved.asOf(),saved.attempt()+1);
        });}catch(DataIntegrityViolationException e){throw busy(member);}
        worker.submit(()->analyze(in));return get(id,member,job);
    }
    public ObjectNode pause(UUID id,long member,UUID job){
        owner(id,member);configured();
        var saved=tx.execute(status->{
            var current=state(id,member,job,true);
            if(!Set.of("RUNNING","PAUSING","PAUSED","INTERRUPTED").contains(current.status()))throw new CommonException(CommonErrorCode.STATE_CONFLICT);
            if(Set.of("RUNNING","PAUSING").contains(current.status()))pausing(new Input(job,null,current.asOf(),current.attempt()),null);
            return current;
        });
        if(Set.of("RUNNING","PAUSING").contains(saved.status())){
            var in=new Input(job,null,saved.asOf(),saved.attempt());
            if(stopRemote(in))terminal(in,"PAUSED",null);else pausing(in,"STOP_NOT_CONFIRMED");
        }
        return get(id,member,job);
    }
    private boolean active(Input in){return jdbc.queryForObject("SELECT count(*) FROM manual_review_jobs WHERE job_id=? AND attempt=? AND status='RUNNING'",Integer.class,in.job(),in.attempt())==1;}
    private String path(Input in){return "/tasks/"+in.job()+"/"+in.attempt();}
    private HttpRequest request(String method,String path,JsonNode body,long seconds){
        return HttpRequest.newBuilder(URI.create(endpoint+path)).header("X-Internal-Token",token).header("Content-Type","application/json")
            .timeout(Duration.ofSeconds(seconds)).method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body.toString())).build();
    }
    private JsonNode remote(String method,String path,JsonNode body,long seconds)throws Exception{
        var response=http.send(request(method,path,body,seconds),HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200)throw new ProcessingFailure(response.statusCode()==409?"OCR_BUSY":"OCR_OR_LLM_UNAVAILABLE");
        if(response.body().getBytes(StandardCharsets.UTF_8).length>10*1024*1024)throw new ProcessingFailure("RESULT_TOO_LARGE");
        return parse(response.body());
    }
    Stop stop(Input in){
        try{return remote("POST",path(in)+"/close",null,12).path("stopped").asBoolean()?Stop.STOPPED:Stop.UNCONFIRMED;}
        catch(InterruptedException e){Thread.currentThread().interrupt();return Stop.UNCONFIRMED;}
        catch(Exception e){return unreachable(e)?Stop.UNREACHABLE:Stop.UNCONFIRMED;}
    }
    /** 연결 거부·주소 없음만 '서비스 없음'으로 본다. 응답 지연(시간 초과)은 처리 중일 수 있으므로 아니다 */
    static boolean unreachable(Throwable e){
        for(Throwable t=e;t!=null;t=t.getCause()){
            if(t instanceof java.net.http.HttpTimeoutException)return false;
            if(t instanceof java.net.ConnectException||t instanceof java.net.UnknownHostException||t instanceof java.nio.channels.UnresolvedAddressException)return true;
        }
        return false;
    }
    private boolean stopRemote(Input in){return stop(in)!=Stop.UNCONFIRMED;}
    /** 시작·이어하기 직전(입력 검증 뒤)에 검토 서비스가 떠 있는지 확인한다. 없으면 작업을 만들지 않는다 */
    private void requireAvailable(){
        try{
            var response=http.send(HttpRequest.newBuilder(URI.create(endpoint+"/health")).header("X-Internal-Token",token).timeout(Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.discarding());
            if(response.statusCode()==200)return;
        }catch(InterruptedException e){Thread.currentThread().interrupt();}catch(Exception ignored){}
        throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_UNAVAILABLE);
    }
    /**
     * 중단 확인을 받지 못한 PAUSING 작업 정리. 다시 중단을 요청해 확인되거나 서비스가 없으면 바로,
     * 확인이 계속 안 되면 STOP_GIVE_UP 뒤에 INTERRUPTED(이어하기 가능)로 끝낸다. 늦은 결과는 attempt 로 막힌다.
     */
    @Scheduled(initialDelayString="${manual-review.reclaim-delay-ms:60000}",fixedDelayString="${manual-review.reclaim-delay-ms:60000}")
    public void reclaimStalePausing(){
        var pausing=jdbc.query("SELECT job_id,attempt,as_of,updated_at<now()-make_interval(secs=>?) FROM manual_review_jobs WHERE status='PAUSING'",
            (rs,n)->Map.entry(new Input(rs.getObject(1,UUID.class),null,rs.getDate(3).toLocalDate(),rs.getInt(2)),rs.getBoolean(4)),STOP_GIVE_UP.toSeconds());
        for(var entry:pausing){
            var in=entry.getKey();
            switch(stop(in)){
                case UNREACHABLE->terminal(in,"INTERRUPTED","SERVICE_UNAVAILABLE");
                case STOPPED->terminal(in,"INTERRUPTED","STOP_CONFIRMED_LATE");
                case UNCONFIRMED->{if(entry.getValue())terminal(in,"INTERRUPTED","STOP_TIMEOUT");}
            }
        }
    }
    private void pausing(Input in,String error){
        // 이미 PAUSING 이면 updated_at 을 그대로 둔다. 15분 자동 정리(STOP_GIVE_UP)는 처음 PAUSING 이 된 때부터 센다.
        // (재시도 버튼·서버 재시작마다 시계가 다시 시작되면 잠금이 끝없이 늘어난다)
        jdbc.update("UPDATE manual_review_jobs SET error_code=?,updated_at=CASE WHEN status='PAUSING' THEN updated_at ELSE now() END,status='PAUSING',stage='PAUSING' WHERE job_id=? AND attempt=? AND status IN ('RUNNING','PAUSING')",error,in.job(),in.attempt());
    }
    private void terminal(Input in,String status,String error){
        String expected="PAUSED".equals(status)?"'PAUSING'":"INTERRUPTED".equals(status)?"'RUNNING','PAUSING'":"'RUNNING'";
        jdbc.update("""
            UPDATE manual_review_jobs SET status=?,stage=?,error_code=?,elapsed_ms=elapsed_ms+CASE WHEN attempt_started_at IS NULL THEN 0
            ELSE GREATEST(0,EXTRACT(EPOCH FROM(now()-attempt_started_at))*1000)::bigint END,attempt_started_at=NULL,finished_at=now(),updated_at=now()
            WHERE job_id=? AND attempt=? AND status IN ("""+expected+")",status,status,error,in.job(),in.attempt());
    }
    /** cached 가 있으면 OCR 없이 저장된 추출 결과로 검토한다(/pages/{page}/review), 없으면 기존처럼 OCR 부터 한다(/pages/{page}) */
    private JsonNode page(Input in,int page,long deadline,JsonNode cached,boolean review)throws Exception{
        var body=mapper.createObjectNode().put("asOf",in.asOf().toString());
        // 통합 검토에서는 오탈자를 Claude 가 맡으므로 검토 서비스의 Qwen 오탈자 검사를 끈다(지원 종료 검사만 남는다)
        if(review)body.put("typo",false);
        String route="/pages/"+page;
        if(cached!=null){body.set("extraction",cached);route+="/review";}
        long remaining=Math.max(1,TimeUnit.NANOSECONDS.toSeconds(deadline-System.nanoTime()));
        var future=http.sendAsync(request("POST",path(in)+route,body,remaining),HttpResponse.BodyHandlers.ofString());
        try{
            while(active(in)){
                if(System.nanoTime()>deadline)throw new ProcessingFailure("TIME_LIMIT");
                try{
                    var response=future.get(1,TimeUnit.SECONDS);
                    if(response.statusCode()!=200)throw new ProcessingFailure(response.statusCode()==409?"OCR_BUSY":"PAGE_ANALYSIS_FAILED");
                    if(response.body().getBytes(StandardCharsets.UTF_8).length>10*1024*1024)throw new ProcessingFailure("RESULT_TOO_LARGE");
                    return parse(response.body());
                }catch(TimeoutException wait){
                    try{
                        var progress=remote("GET",path(in)+"/progress",null,2);String stage=progress.path("stage").asText();
                        if(progress.path("currentPage").asInt()==page&&Set.of("EXTRACTING","REVIEWING","PAGE_DONE").contains(stage))
                            jdbc.update("UPDATE manual_review_jobs SET stage=?,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",stage,in.job(),in.attempt());
                    }catch(Exception ignored){}
                }
            }
            return null;
        }finally{if(!future.isDone())future.cancel(true);}
    }
    private ObjectNode aggregate(UUID job,int total,LocalDate asOf){
        var results=jdbc.query("SELECT output::text FROM manual_review_pages WHERE job_id=? ORDER BY page_no",(rs,n)->parse(rs.getString(1)),job);
        var out=mapper.createObjectNode().put("pageCount",total).put("asOf",asOf.toString()).put("status","COMPLETED").put("ocrModel","PaddleOCR-VL-1.6");
        String[] counters={"reviewedChunks","failedChunks","retriedChunks","blockCount","nativePageCount","ocrPageCount","extractedCharacterCount"};
        for(String counter:counters)out.put(counter,0);
        var candidates=new LinkedHashMap<String,JsonNode>();var warnings=new LinkedHashSet<String>();var failures=out.putObject("failureCodes");
        for(var result:results){
            if("PARTIAL".equals(result.path("status").asText()))out.put("status","PARTIAL");
            for(String counter:counters)out.put(counter,out.path(counter).asInt()+result.path(counter).asInt());
            for(var candidate:result.path("candidates"))candidates.put(candidate.path("id").asText(),candidate);
            for(var warning:result.path("warnings"))warnings.add(warning.asText());
            result.path("failureCodes").fields().forEachRemaining(entry->failures.put(entry.getKey(),failures.path(entry.getKey()).asInt()+entry.getValue().asInt()));
            out.set("catalogProducts",result.path("catalogProducts"));out.put("catalogVersion",result.path("catalogVersion").asText());
        }
        out.set("candidates",mapper.valueToTree(candidates.values()));out.set("warnings",mapper.valueToTree(warnings));
        if(out.path("extractedCharacterCount").asInt()>2_000_000)throw new ProcessingFailure("TEXT_TOO_LARGE");
        if(out.toString().getBytes(StandardCharsets.UTF_8).length>10*1024*1024)throw new ProcessingFailure("RESULT_TOO_LARGE");
        return out;
    }
    /** 원본 SHA-256·추출기 버전·페이지로 찾는 추출 결과. 조회 실패는 캐시 없음으로 보고 OCR 경로를 쓴다 */
    private JsonNode cachedPage(String sha,String extractor,int page){
        try{
            var rows=jdbc.query("SELECT extraction::text FROM document_page_extractions WHERE sha256=? AND extractor_version=? AND page_no=?",(rs,n)->parse(rs.getString(1)),sha,extractor,page);
            return rows.isEmpty()?null:rows.getFirst();
        }catch(RuntimeException e){
            logger.warn("Manual review page cache lookup skipped: page={} reason={}",page,e.getClass().getSimpleName());
            return null;
        }
    }
    /** 다른 단계(요약·통합 검토)가 같은 원본의 추출 결과를 읽을 때 쓴다. 이번 단계의 06 검토는 페이지별 cachedPage 를 쓴다 */
    public List<JsonNode> cachedPages(String sha256,String extractorVersion){
        return jdbc.query("SELECT extraction::text FROM document_page_extractions WHERE sha256=? AND extractor_version=? ORDER BY page_no",(rs,n)->parse(rs.getString(1)),sha256,extractorVersion);
    }
    /** 캐시 저장 실패는 페이지 실패가 아니다. 문서 내용 없이 경고만 남긴다 */
    private void cachePage(String sha,String extractor,int page,int total,JsonNode extraction){
        try{
            jdbc.update("INSERT INTO document_page_extractions(sha256,extractor_version,page_no,page_count,extraction) VALUES(?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING",sha,extractor,page,total,extraction.toString());
        }catch(RuntimeException e){
            logger.warn("Manual review page cache write skipped: page={} reason={}",page,e.getClass().getSimpleName());
        }
    }
    private void checkpoint(Input in,int page,int total,JsonNode result){
        if(result.path("page").asInt()!=page||result.path("pageCount").asInt()!=total||!result.path("candidates").isArray()
                ||!Set.of("COMPLETED","PARTIAL").contains(result.path("status").asText()))throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
        for(var candidate:result.path("candidates"))if(candidate.path("page").asInt()!=page||!"NEEDS_REVIEW".equals(candidate.path("status").asText()))throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
        tx.executeWithoutResult(status->{
            jdbc.queryForObject("SELECT attempt FROM manual_review_jobs WHERE job_id=? FOR UPDATE",Integer.class,in.job());
            if(!active(in))return;
            boolean complete=result.path("failedChunks").asInt()==0&&result.path("emptyPages").isEmpty();
            // extraction 은 캐시에만 둔다. 페이지 결과에는 넣지 않아 중복 저장을 막는다
            JsonNode stored=result.deepCopy();
            if(stored instanceof ObjectNode object)object.remove("extraction");
            jdbc.update("""
                INSERT INTO manual_review_pages(job_id,page_no,complete,output) VALUES(?,?,?,?::jsonb)
                ON CONFLICT(job_id,page_no) DO UPDATE SET complete=EXCLUDED.complete,output=EXCLUDED.output,updated_at=now()
                """,in.job(),page,complete,stored.toString());
            var out=aggregate(in.job(),total,in.asOf());
            int count=jdbc.queryForObject("SELECT count(*) FROM manual_review_pages WHERE job_id=? AND complete",Integer.class,in.job());
            jdbc.update("UPDATE manual_review_jobs SET completed_pages=?,output=?::jsonb,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",count,out.toString(),in.job(),in.attempt());
        });
    }
    /** options 가 있는 통합 검토 작업의 설정·배치 상태. 예전 작업이면 null */
    private Review review(UUID job){
        var rows=jdbc.query("SELECT submission_id,member_id,options::text,claude_batch_id,claude_fingerprint FROM manual_review_jobs WHERE job_id=?",
            (rs,n)->new Review(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3)==null?null:(ObjectNode)parse(rs.getString(3)),rs.getString(4),rs.getString(5)),job);
        return rows.isEmpty()||rows.getFirst().options()==null?null:rows.getFirst();
    }
    /** Claude 배치 관련 호출. 실패는 검토 서비스 detail 의 코드만 남긴다(본문·응답은 저장하지 않는다) */
    private JsonNode defect(String method,String route,JsonNode body,long seconds)throws Exception{
        var response=http.send(request(method,route,body,seconds),HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200){
            String code="OCR_OR_LLM_UNAVAILABLE";
            try{String detail=mapper.readTree(response.body()).path("detail").asText("");if(CODE.matcher(detail).matches())code=detail;}catch(Exception ignored){}
            throw new ProcessingFailure(code);
        }
        if(response.body().getBytes(StandardCharsets.UTF_8).length>10*1024*1024)throw new ProcessingFailure("RESULT_TOO_LARGE");
        return parse(response.body());
    }
    /** 후보 id: "c-" + SHA-256(기준|첫 문서 근거 page:blockId|정규화 인용|제목) 앞 20자 */
    static String candidateId(String criterion,String reference,String quote,String title){
        String normal=quote==null?"":quote.replaceAll("\\s+"," ").strip();
        return "c-"+TestSetSummaryService.sha256(criterion+"|"+reference+"|"+normal+"|"+title).substring(0,20);
    }
    /**
     * 같은 후보 판단 키: SHA-256(기준 + "|" + 정규화 대표 문구) 앞 24자. 대표 문구는 첫 문서 근거 인용, 문서 근거가 없으면 제목.
     * 페이지 번호는 넣지 않는다(매뉴얼이 고쳐지면 페이지가 밀린다). 정규화: NFC, 공백 연속은 한 칸, 앞뒤 공백 제거
     */
    static String matchKey(JsonNode c){
        JsonNode first=c.path("evidence").path("document").path(0);
        String text=first.isObject()?first.path("quote").asText(""):c.path("title").asText("");
        String normal=Normalizer.normalize(text,Normalizer.Form.NFC).replaceAll("\\s+"," ").strip();
        return TestSetSummaryService.sha256(c.path("criterionId").asText("")+"|"+normal).substring(0,24);
    }
    /** 같은 제출의 다른 작업에서 이미 판정한 후보. 같은 matchKey 가 여럿이면 가장 최근 판정 하나만 남기고, 최근 순으로 돌려준다 */
    private record PriorDecision(String key,String criterionId,String title,String quote,String decision,String jobId,Instant decidedAt,String quality,String severity){
        ObjectNode asPreviousDecision(ObjectMapper mapper){
            return mapper.createObjectNode().put("decision",decision).put("jobId",jobId).put("decidedAt",decidedAt.toString())
                .put("qualityCharacteristic",quality).put("severity",severity);
        }
        ObjectNode asContext(ObjectMapper mapper){
            return mapper.createObjectNode().put("criterionId",criterionId).put("decision",decision).put("title",title).put("quote",quote);
        }
    }
    private LinkedHashMap<String,PriorDecision> priorDecisions(UUID submission,UUID job){
        var rows=jdbc.query("""
            SELECT j.job_id,d.decided_at,d.decision,d.quality_characteristic,d.severity,c.value::text
            FROM manual_review_decisions d
            JOIN manual_review_jobs j ON j.job_id=d.job_id
            CROSS JOIN LATERAL jsonb_array_elements(COALESCE(j.output->'candidates','[]'::jsonb)) c
            WHERE j.submission_id=? AND j.job_id<>? AND c.value->>'id'=d.candidate_id
            ORDER BY d.decided_at DESC
            """,(rs,n)->{
            var candidate=parse(rs.getString(6));
            String key=matchKey(candidate);
            String quote=candidate.path("evidence").path("document").path(0).path("quote").asText("");
            String title=candidate.path("title").asText("");
            return new PriorDecision(key,candidate.path("criterionId").asText(""),title.length()>500?title.substring(0,500):title,
                quote.length()>200?quote.substring(0,200):quote,rs.getString(3),rs.getString(1),rs.getTimestamp(2).toInstant(),rs.getString(4),rs.getString(5));
        },submission,job);
        var result=new LinkedHashMap<String,PriorDecision>();
        for(var row:rows)result.putIfAbsent(row.key(),row);
        return result;
    }
    /** 맥락에 넣는 이전 판정(기각·확인 모두, 최근 순 최대 200건). 배치 제출 때 한 번 정하고 options 에 남겨 이어하기에서 그대로 쓴다 */
    private ArrayNode priorContext(UUID submission,UUID job){
        var array=mapper.createArrayNode();
        int count=0;
        for(var prior:priorDecisions(submission,job).values()){
            if(count++>=200)break;
            array.add(prior.asContext(mapper));
        }
        return array;
    }
    /** 화면 기존 항목(page/quote/reason)을 채우고 id 를 확정한다. 첫 문서 근거(없으면 문서 간 근거)에서 page·quote 를 가져온다 */
    private static void finish(ObjectNode c){
        JsonNode first=c.path("evidence").path("document").path(0);
        if(first.isMissingNode())first=c.path("evidence").path("documents").path(0);
        String reference="";
        if(first.isObject()){
            if(first.has("page"))c.put("page",first.path("page").asInt());else c.putNull("page");
            c.put("quote",first.path("quote").asText(""));
            if(first.has("page"))reference=first.path("page").asInt()+":"+first.path("blockId").asText("");
        }else{c.putNull("page");c.putNull("quote");}
        if(!c.hasNonNull("description"))c.put("description",c.path("reason").asText(c.path("title").asText("")));
        c.put("reason",c.path("description").asText(""));
        if(!c.hasNonNull("id"))c.put("id",candidateId(c.path("criterionId").asText(""),reference,c.path("quote").asText(""),c.path("title").asText("")));
    }
    /** 코드 후보: 원래 필드는 두고 출처·기준·대상·문서 근거만 더한다 */
    private static ObjectNode eolCandidate(JsonNode raw,String filename){
        var c=(ObjectNode)raw.deepCopy();
        c.put("source","CODE").put("criterionId","D-DOC-19");
        c.putArray("targets").add("["+filename+" p."+c.path("page").asInt()+"]");
        var block=c.putObject("evidence").putArray("document").addObject().put("page",c.path("page").asInt()).put("blockId",c.path("blockId").asText(""));
        if(c.hasNonNull("bbox"))block.set("bbox",c.get("bbox"));
        block.put("quote",c.path("quote").asText(""));
        finish(c);
        return c;
    }
    private static ObjectNode claudeCandidate(JsonNode raw){
        var c=(ObjectNode)raw.deepCopy();
        c.put("type","CLAUDE").put("source","CLAUDE").put("status","NEEDS_REVIEW");
        if(!c.has("targets"))c.putArray("targets");
        finish(c);
        return c;
    }
    /** 시험 세트 요약의 문서 간 차이(D-CON-05)와 업체 요청(REQUEST) 후보. 요청은 근거 없이 둔다 */
    private List<ObjectNode> summaryCandidates(UUID summaryId){
        var summary=parse(jdbc.queryForObject("SELECT output::text FROM test_set_summaries WHERE summary_id=?",String.class,summaryId));
        var out=new ArrayList<ObjectNode>();
        for(var diff:summary.path("crossDocumentDifferences")){
            var c=mapper.createObjectNode().put("type","SUMMARY").put("source","SUMMARY").put("criterionId","D-CON-05").put("status","NEEDS_REVIEW")
                .put("title",diff.path("topic").asText("")).put("description",diff.path("note").asText(""));
            c.putArray("targets");
            var evidence=c.putObject("evidence");evidence.putArray("document");evidence.putArray("screens");evidence.putArray("execution");
            var documents=evidence.putArray("documents");
            for(var statement:diff.path("statements"))documents.addObject().put("role",statement.path("role").asText("")).put("quote",statement.path("quote").asText(""));
            c.putNull("typo");c.putNull("coverage");c.putNull("uncertainty");
            finish(c);out.add(c);
        }
        for(var request:summary.path("requests")){
            var c=mapper.createObjectNode().put("type","SUMMARY").put("source","SUMMARY").put("criterionId","REQUEST").put("status","NEEDS_REVIEW")
                .put("title",request.path("item").asText("")).put("description",request.path("reason").asText(""));
            c.putArray("targets");
            var evidence=c.putObject("evidence");evidence.putArray("document");evidence.putArray("screens");evidence.putArray("execution");evidence.putArray("documents");
            c.putNull("typo");c.putNull("coverage");c.putNull("uncertainty");
            finish(c);out.add(c);
        }
        return out;
    }
    /** 페이지 자료. 캐시에 글자가 없는 페이지는 빼고 경고만 남긴다. blocks 는 추출 결과 그대로 보낸다(blockId 포함) */
    private ArrayNode pageBlocks(String sha,String extractor,int total,ObjectNode output){
        var cached=new HashMap<Integer,JsonNode>();
        jdbc.query("SELECT page_no,extraction::text FROM document_page_extractions WHERE sha256=? AND extractor_version=?",rs->{cached.put(rs.getInt(1),parse(rs.getString(2)));},sha,extractor);
        var pages=mapper.createArrayNode();var warnings=output.withArray("warnings");
        for(int page=1;page<=total;page++){
            var extraction=cached.get(page);
            if(extraction==null){warnings.add("PAGE_TEXT_UNAVAILABLE:p"+page);continue;}
            var blocks=extraction.path("blocks");
            pages.addObject().put("page",page).set("blocks",blocks.isArray()?blocks:mapper.createArrayNode());
        }
        return pages;
    }
    /** 검토 서비스 호출 본문 중 근거 자료(시험 세트 요약·화면·실행). 원본이 바뀌었으면 CONTEXT_CHANGED */
    private ObjectNode context(Review review,List<String> checks,ArrayNode previous){
        var options=review.options();
        var summary=jdbc.query("SELECT output::text FROM test_set_summaries WHERE summary_id=? AND status='COMPLETED'",(rs,n)->parse(rs.getString(1)),
            UUID.fromString(options.path("summaryId").asText()));
        if(summary.isEmpty())throw new ProcessingFailure("CONTEXT_CHANGED");
        var context=mapper.createObjectNode();
        context.putObject("summary").put("summaryId",options.path("summaryId").asText()).set("output",summary.getFirst());
        context.set("screens",checks.contains("DOC_MENU")?screens(review):mapper.nullNode());
        context.set("execution",checks.contains("DOC_EXECUTION")?execution(review):mapper.nullNode());
        context.set("previousDecisions",previous);
        return context;
    }
    /**
     * 화면 근거: 02 수집 페이지(항상)와, 같은 수집을 쓴 승인 메뉴가 있을 때만 그 메뉴의 실제 수집 노드·승인 행(연결 힌트).
     * 행의 기능명·설명은 화면 근거가 아니다. 수집 작업이 COMPLETED 로 없거나 메뉴가 바뀌었으면 CONTEXT_CHANGED
     */
    private ObjectNode screens(Review review){
        var options=review.options();
        String crawl=options.path("crawlJobId").asText("");
        if(crawl.isBlank()||!crawlCompleted(review.submission(),review.member(),crawl))throw new ProcessingFailure("CONTEXT_CHANGED");
        var screens=mapper.createObjectNode();
        var nodes=mapper.createArrayNode();var rows=mapper.createArrayNode();
        if(options.hasNonNull("menuJobId")){
            var menu=menuJob(review.submission(),review.member(),UUID.fromString(options.path("menuJobId").asText()));
            if(menu==null||!"APPROVED".equals(menu.path("status").asText())||menu.path("stale").asBoolean()||!crawl.equals(menu.path("crawlJobId").asText())
                    ||menu.path("revision").asInt()!=options.path("menuRevision").asInt())throw new ProcessingFailure("CONTEXT_CHANGED");
            var idsByKey=new HashMap<String,List<String>>();
            for(var node:menu.path("webStructure").path("nodes")){
                String nodeId=node.path("sourceId").asText();
                nodes.addObject().put("id",nodeId).put("kind",node.path("kind").asText()).put("location",node.path("location").asText())
                    .set("path",node.path("path").deepCopy());
                idsByKey.computeIfAbsent(node.path("menuKey").asText(),key->new ArrayList<>()).add(nodeId);
            }
            for(var row:menu.path("output").path("rows")){
                var ids=mapper.createArrayNode();
                for(var key:row.path("matchedMenuKeys"))for(String nodeId:idsByKey.getOrDefault(key.asText(),List.of()))ids.add(nodeId);
                rows.addObject().put("rowId",row.path("rowId").asText()).put("functionName",row.path("functionName").asText())
                    .put("location",row.path("location").asText()).set("nodeIds",ids);
            }
            screens.put("menuJobId",options.path("menuJobId").asText()).put("menuRevision",menu.path("revision").asInt());
        }else{
            screens.putNull("menuJobId");screens.putNull("menuRevision");
        }
        var pages=jdbc.query("SELECT page_index,COALESCE(url,''),COALESCE(title,''),COALESCE(left(body_text,1500),'') FROM playwright_crawl_pages WHERE job_id=? ORDER BY page_index",
            (rs,n)->mapper.createObjectNode().put("id","page:"+rs.getInt(1)).put("url",rs.getString(2)).put("title",rs.getString(3)).put("text",rs.getString(4)),
            UUID.fromString(crawl));
        screens.put("crawlJobId",crawl);
        screens.set("nodes",nodes);screens.set("pages",mapper.valueToTree(pages));screens.set("rows",rows);
        return screens;
    }
    /** 실행 근거: 수행 완료이고 결과가 P/F/N/A 인 항목만. 각 문자열은 500자까지 */
    private ObjectNode execution(Review review){
        var run=executionRun(review.submission(),review.member(),UUID.fromString(review.options().path("executionRunId").asText()));
        if(run==null)throw new ProcessingFailure("CONTEXT_CHANGED");
        var items=mapper.createArrayNode();
        for(var item:run.path("snapshot").path("items")){
            if(!graded(item))continue;
            var tc=item.path("tc");
            items.addObject().put("caseId",item.path("caseId").asText()).put("featureId",item.path("featureId").asText())
                .put("title",limit(tc.path("scenario"))).put("steps",limit(tc.path("inputs"))).put("expected",limit(tc.path("expectedResult")))
                .put("result",item.path("result").asText()).put("actualResult",limit(item.path("actualResult"))).put("reason",limit(item.path("reason")));
        }
        return mapper.createObjectNode().put("runId",run.path("runId").asText()).set("items",items);
    }
    private static String limit(JsonNode value){
        String text=value.isTextual()?value.asText():"";
        return text.length()>500?text.substring(0,500):text;
    }
    private ObjectNode claudeBody(Input in,Review review,List<String> checks,ArrayNode pages,ArrayNode previous){
        var body=mapper.createObjectNode().put("jobId",in.job().toString()).put("attempt",in.attempt());
        body.set("checks",mapper.valueToTree(checks));
        body.set("pages",pages);
        body.set("context",context(review,checks,previous));
        return body;
    }
    /** 대기 상태를 기록하고 배치가 끝날 때까지 30초 간격으로 조회한다. 일시정지·attempt 교체는 false */
    private boolean awaitEnded(Input in,String batch,Instant submittedAt)throws Exception{
        jdbc.update("UPDATE manual_review_jobs SET stage='CLAUDE_WAITING',updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",in.job(),in.attempt());
        Instant next=Instant.now();
        while(true){
            if(!active(in))return false;
            if(Instant.now().isAfter(submittedAt.plus(CLAUDE_LIMIT)))throw new ProcessingFailure("CLAUDE_BATCH_TIMEOUT");
            if(!Instant.now().isBefore(next)){
                if("ended".equals(defect("GET","/defect-reviews/batches/"+batch,null,15).path("status").asText()))return true;
                next=Instant.now().plus(CLAUDE_POLL);
            }
            Thread.sleep(1000);
        }
    }
    /**
     * Claude 단계. 배치를 한 번만 제출하고(batchId 저장), 끝나면 결과를 검증된 후보로 합친다.
     * 입력은 제출 때와 같아야 한다(내용 지문 비교). 반환 null 은 일시정지·attempt 교체로 이 실행이 끝났다는 뜻이다.
     */
    private ClaudeEnd claude(Input in,Review review,String sha,String extractor,int total,ObjectNode output)throws Exception{
        var checks=new ArrayList<String>();review.options().path("checks").forEach(c->checks.add(c.asText()));
        var pages=pageBlocks(sha,extractor,total,output);
        boolean claudeNeeded=checks.stream().anyMatch(CLAUDE_CHECKS::contains);
        if(claudeNeeded&&pages.isEmpty())output.withArray("warnings").add("CLAUDE_NO_PAGE_TEXT");
        String batch=review.batch(),fingerprint=review.fingerprint();
        JsonNode chunks=mapper.createArrayNode(),verified=null;
        if(claudeNeeded&&!pages.isEmpty()){
            // 이전 판정은 제출 때 한 번 정해 options 에 남긴다. 이어하기에서 다시 조회하면 사용자가 판정을 바꾼 것만으로 CONTEXT_CHANGED 가 난다
            // 텍스트로 저장한다: JSONB 는 키 순서를 바꿔서 지문이 달라지기 때문
            ArrayNode previous=batch==null?priorContext(review.submission(),in.job())
                :(ArrayNode)parse(review.options().path("previousDecisions").asText("[]"));
            var body=claudeBody(in,review,checks,pages,previous);
            var forDigest=body.deepCopy();forDigest.remove("attempt");
            String digest=hash(forDigest.toString().getBytes(StandardCharsets.UTF_8));
            Instant submittedAt;
            if(batch==null){
                if(!active(in))return null;
                jdbc.update("UPDATE manual_review_jobs SET stage='CLAUDE_SUBMITTING',updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",in.job(),in.attempt());
                var submitted=defect("POST","/defect-reviews/batches",body,120);
                batch=submitted.path("batchId").asText();fingerprint=submitted.path("fingerprint").asText();
                if(!SAFE_ID.matcher(batch).matches()||fingerprint.isBlank()||fingerprint.length()>200||!submitted.path("chunks").isArray())
                    throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
                chunks=submitted.path("chunks");
                submittedAt=Instant.now();
                var extra=mapper.createObjectNode().put("inputDigest",digest).put("claudeSubmittedAt",submittedAt.toString());
                extra.set("chunks",chunks);extra.put("previousDecisions",previous.toString());
                // 배치 id 를 저장한 뒤에는 다시 제출하지 않는다(비용). 저장이 안 되면(attempt 교체) 이 실행은 끝낸다
                if(jdbc.update("UPDATE manual_review_jobs SET claude_batch_id=?,claude_fingerprint=?,options=options||?::jsonb,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",
                        batch,fingerprint,extra.toString(),in.job(),in.attempt())!=1)return null;
            }else{
                if(!SAFE_ID.matcher(batch).matches())throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
                if(!digest.equals(review.options().path("inputDigest").asText()))throw new ProcessingFailure("CONTEXT_CHANGED");
                chunks=review.options().path("chunks");
                submittedAt=Instant.parse(review.options().path("claudeSubmittedAt").asText());
            }
            if(!awaitEnded(in,batch,submittedAt))return null;
            if(!active(in))return null;
            jdbc.update("UPDATE manual_review_jobs SET stage='CLAUDE_VERIFYING',updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",in.job(),in.attempt());
            verified=defect("POST","/defect-reviews/batches/"+batch+"/results",body,300);
            if(!fingerprint.equals(verified.path("fingerprint").asText()))throw new ProcessingFailure("FINGERPRINT_CHANGED");
        }
        // 실패 묶음: 일부면 PARTIAL, 전부면 FAILED(첫 실패 코드)
        String status=output.path("status").asText();String error=null;
        JsonNode failures=verified==null?null:verified.path("failures");
        if(failures==null||!failures.isArray())failures=mapper.createArrayNode();
        if(failures.size()>0){
            if(failures.size()>=chunks.size()){status="FAILED";error=failures.path(0).path("code").asText("CLAUDE_FAILED");}
            else status="PARTIAL";
        }
        // 후보 합치기: 페이지 단계 후보(EOL) + Claude 후보 + 요약 후보(DOC_DOC). id 가 같으면 먼저 온 것
        var document=manual(review.submission());
        String filename=document==null?"":Objects.toString(document.originalFilename(),"");
        var all=new ArrayList<ObjectNode>();
        for(var candidate:output.path("candidates")){
            if("EOL_SOFTWARE".equals(candidate.path("type").asText()))all.add(eolCandidate(candidate,filename));
            else{var copy=(ObjectNode)candidate.deepCopy();finish(copy);all.add(copy);}
        }
        if(verified!=null)for(var candidate:verified.path("candidates"))all.add(claudeCandidate(candidate));
        if(checks.contains("DOC_DOC"))all.addAll(summaryCandidates(UUID.fromString(review.options().path("summaryId").asText())));
        var unique=new LinkedHashMap<String,ObjectNode>();
        for(var candidate:all)unique.putIfAbsent(candidate.path("id").asText(),candidate);
        // 같은 후보의 이전 판정(다른 작업). 표시만 하고 판정을 옮기지는 않는다. 결과는 이 시점의 기준으로 고정된다
        var prior=priorDecisions(review.submission(),in.job());
        var list=mapper.createArrayNode();
        for(var candidate:unique.values()){
            String key=matchKey(candidate);
            candidate.put("matchKey",key);
            var previous=prior.get(key);
            if(previous!=null)candidate.set("previousDecision",previous.asPreviousDecision(mapper));
            list.add(candidate);
        }
        var claude=mapper.createObjectNode();
        claude.put("batchId",batch).put("fingerprint",fingerprint);
        claude.put("model",verified==null?null:verified.path("model").asText(null));
        JsonNode usage=verified==null?null:verified.path("usage");
        claude.set("usage",usage==null||!usage.isObject()?mapper.createObjectNode():usage);
        claude.set("failures",failures);
        JsonNode unverified=verified==null?null:verified.path("unverified");
        claude.set("unverified",unverified==null||!unverified.isArray()?mapper.createArrayNode():unverified);
        claude.set("chunks",chunks);
        var options=review.options().deepCopy();options.remove(List.of("inputDigest","claudeSubmittedAt","chunks","previousDecisions"));
        output.set("candidates",list);output.set("claude",claude);output.set("options",options);output.put("status",status);
        if(output.toString().getBytes(StandardCharsets.UTF_8).length>10*1024*1024)throw new ProcessingFailure("RESULT_TOO_LARGE");
        if(jdbc.update("UPDATE manual_review_jobs SET output=?::jsonb,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",output.toString(),in.job(),in.attempt())!=1)return null;
        return new ClaudeEnd(status,error);
    }

    /** 최신 요약이 실패했는지(이 제출). 요약 대기를 실패로 끝내는 기준이다 */
    private boolean latestSummaryFailed(UUID submission){
        return "FAILED".equals(jdbc.query("SELECT status FROM test_set_summaries WHERE submission_id=? ORDER BY created_at DESC LIMIT 1",
            (rs,n)->rs.getString(1),submission).stream().findFirst().orElse(""));
    }
    /**
     * 요약이 필요한 통합 검토는 페이지 추출 뒤, Claude 맥락을 만들기 전에 요약이 생길 때까지 기다린다.
     * 생기면 summaryId 를 options 에 저장하고 요약 대기 표시를 지운다. 일시정지·attempt 교체면 null.
     */
    private Review awaitSummary(Input in,Review review)throws InterruptedException{
        var options=review.options();
        var checks=new ArrayList<String>();options.path("checks").forEach(c->checks.add(c.asText()));
        if(!needsSummary(checks)||options.hasNonNull("summaryId"))return review;
        jdbc.update("UPDATE manual_review_jobs SET stage='SUMMARY_WAITING',updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",in.job(),in.attempt());
        Instant limit=Instant.now().plus(SUMMARY_LIMIT);
        Instant next=Instant.now();
        while(true){
            if(!active(in))return null;
            if(!Instant.now().isBefore(next)){
                var fresh=summaries.fresh(review.submission());
                if(fresh.isPresent()){
                    var saved=mapper.createObjectNode().put("summaryId",fresh.get().summaryId().toString());
                    if(jdbc.update("UPDATE manual_review_jobs SET options=(options-'summaryPending')||?::jsonb,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",
                            saved.toString(),in.job(),in.attempt())!=1)return null;
                    return review(in.job());
                }
                if(latestSummaryFailed(review.submission()))throw new ProcessingFailure("TEST_SET_SUMMARY_FAILED");
                next=Instant.now().plus(SUMMARY_POLL);
            }
            if(Instant.now().isAfter(limit))throw new ProcessingFailure("TEST_SET_SUMMARY_FAILED");
            Thread.sleep(Math.min(1000,SUMMARY_POLL.toMillis()));
        }
    }

    private void analyze(Input in){
        String failure=null;
        try{
            if(!active(in))return;
            var review=review(in.job());
            var body=mapper.createObjectNode().put("pdfBase64",Base64.getEncoder().encodeToString(in.bytes())).put("asOf",in.asOf().toString());
            var prepared=remote("POST",path(in)+"/prepare",body,60);
            int total=prepared.path("totalPages").asInt();String version=prepared.path("processorVersion").asText();
            if(total<1||total>300||version.isBlank())throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
            // extractorVersion 이 없는 구버전 응답이면 캐시를 쓰지 않고 기존 경로만 쓴다
            String extractor=prepared.path("extractorVersion").asText("");
            boolean cacheable=!extractor.isBlank()&&extractor.length()<=80;
            // 통합 검토는 Claude 단계에 페이지 글자가 필요하므로 캐시가 되는 응답이어야 한다
            if(review!=null&&!cacheable)throw new ProcessingFailure("PAGE_TEXT_UNAVAILABLE");
            String sha=cacheable?hash(in.bytes()):null;
            tx.executeWithoutResult(status->{
                String old=jdbc.queryForObject("SELECT processor_version FROM manual_review_jobs WHERE job_id=? FOR UPDATE",String.class,in.job());
                if(!active(in))return;
                if(old!=null&&!old.equals(version))throw new ProcessingFailure("CONTEXT_CHANGED");
                jdbc.update("UPDATE manual_review_jobs SET total_pages=?,processor_version=?,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",total,version,in.job(),in.attempt());
            });
            long deadline=System.nanoTime()+TimeUnit.HOURS.toNanos(6);
            for(int current=1;current<=total&&active(in);current++){
                if(System.nanoTime()>deadline)throw new ProcessingFailure("TIME_LIMIT");
                if(jdbc.queryForObject("SELECT count(*) FROM manual_review_pages WHERE job_id=? AND page_no=? AND complete",Integer.class,in.job(),current)>0)continue;
                jdbc.update("UPDATE manual_review_jobs SET current_page=?,stage='EXTRACTING',updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",current,in.job(),in.attempt());
                JsonNode cached=cacheable?cachedPage(sha,extractor,current):null;
                var result=page(in,current,deadline,cached,review!=null);
                if(result==null)return;
                // 글자를 읽지 못한 페이지는 저장하지 않는다. 이어하기에서 다시 추출할 기회를 남긴다
                if(cacheable&&cached==null&&result.path("extraction").isObject()&&result.path("extraction").path("emptyPages").isEmpty())cachePage(sha,extractor,current,total,result.path("extraction"));
                checkpoint(in,current,total,result);
            }
            if(active(in)){
                jdbc.update("UPDATE manual_review_jobs SET stage='FINALIZING',updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",in.job(),in.attempt());
                if(!stopRemote(in)){pausing(in,"STOP_NOT_CONFIRMED");return;}
                var output=aggregate(in.job(),total,in.asOf());
                if(review==null){terminal(in,output.path("status").asText(),null);}
                else{
                    review=awaitSummary(in,review);
                    if(review==null)return;
                    var end=claude(in,review,sha,extractor,total,output);
                    // null 이면 일시정지·attempt 교체로 이미 넘어간 것이므로 끝내지 않는다
                    if(end!=null)terminal(in,end.status(),end.error());
                }
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();failure="INTERRUPTED";}
        catch(ProcessingFailure e){failure=e.code;}
        catch(Exception e){failure="OCR_OR_LLM_UNAVAILABLE";}
        finally{
            boolean stopped=stopRemote(in);
            if(failure!=null){if(stopped)terminal(in,"FAILED",failure);else pausing(in,"STOP_NOT_CONFIRMED");}
        }
    }
}
