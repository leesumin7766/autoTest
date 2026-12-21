package com.autotest.test_management_service.application.service;

import com.autotest.common_lib.exception.*;
import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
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

/**
 * 매뉴얼 결함 검토(통합). 참고 자료 6종(글자)과 검토 대상(사용자 매뉴얼·제품설명서, 글자)을 입력으로 쓴다.
 * 1) PREPARING: 검토 대상 글자를 문단 블록으로 나눈다(저장하지 않고 매번 같은 규칙으로 만든다)
 * 2) EOL: 검토 서비스의 글자 기반 지원 종료 검사
 * 3) Claude 배치: 제출 1회, batchId 저장, 이어하기는 같은 배치
 */
@Service
public class ManualReviewService {
    private static final Logger logger=LoggerFactory.getLogger(ManualReviewService.class);
    /** 중단 확인을 받지 못한 PAUSING 작업을 이 시간이 지나면 포기한다. 작업 1개가 전체 매뉴얼 검토를 막지 않게 한다 */
    static final Duration STOP_GIVE_UP=Duration.ofMinutes(15);
    /** 검토 서비스 중단 요청 결과. 연결 자체가 안 되면 그쪽에서 처리 중인 작업도 없다 */
    enum Stop { STOPPED, UNREACHABLE, UNCONFIRMED }
    private static final String META="job_id,manual_file_id,filename,status,created_at,updated_at,as_of,error_code,attempt,total_pages,current_page,completed_pages,stage,processor_version,elapsed_ms,attempt_started_at,finished_at";
    /** 통합 검토(options 가 있는 작업): Claude 단계의 결과가 output.claude 로 저장되기 전까지 '대기 중'이다. 일시정지·실패 뒤에도 이어갈 수 있다 */
    private static final String CLAUDE_PENDING="(options IS NOT NULL AND output->'claude' IS NULL) AS claude_pending";
    static final List<String> CHECKS=List.of("TYPO","EOL","DOC_CONTENT","DOC_REFERENCE","DOC_MENU","DOC_EXECUTION","CHECKLIST");
    static final List<String> DEFAULT_CHECKS=List.of("TYPO","EOL","DOC_CONTENT","DOC_REFERENCE","CHECKLIST");
    /** Claude 배치가 필요한 검사 */
    private static final Set<String> CLAUDE_CHECKS=Set.of("TYPO","DOC_CONTENT","DOC_REFERENCE","DOC_MENU","DOC_EXECUTION","CHECKLIST");
    /** 문서 체크리스트(CHECKLIST): 04 TC 템플릿의 제품설명서·사용자취급설명서 묶음을 그대로 쓴다. 검토 대상 역할 → 템플릿 묶음 */
    static final Map<String,String> CHECKLIST_GROUPS=Map.of("PRODUCT_DESCRIPTION","PRODUCT_DOCUMENT","MANUAL","USER_MANUAL");
    /** Claude 배치 대기 상한과 상태 조회 간격 */
    static final Duration CLAUDE_LIMIT=Duration.ofHours(26);
    static final Duration CLAUDE_POLL=Duration.ofSeconds(30);
    /** 블록 규칙 버전. 입력 지문에 들어가므로 규칙을 바꾸면 기존 작업은 오래됨(stale)이 된다 */
    static final String BLOCK_RULES_VERSION="text-blocks-v1";
    static final int BLOCK_MAX=1000;
    private static final java.util.regex.Pattern SAFE_ID=java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final java.util.regex.Pattern CODE=java.util.regex.Pattern.compile("[A-Z][A-Z0-9_]{0,79}");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SubmissionRepository submissions;
    private final SubmissionPersistenceService persistence;
    private final TransactionTemplate tx;
    private final FunctionalMenuService menus;
    private final TestExecutionService executions;
    private final String endpoint,token;
    private final int referenceMaxChars;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final HttpClient http=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    /** 참고 자료 또는 검토 대상 한 문서(글자 포함). 글자는 저장하지 않고 시작·이어하기 실행 안에서만 쓴다 */
    /** pageStarts: PDF 쪽이 text 의 몇 번째 글자에서 시작하는지(쪽 개념이 없는 형식은 빈 목록) */
    record Doc(SubmissionType role,UUID fileId,String filename,String text,List<Integer> pageStarts) {
        Doc(SubmissionType role,UUID fileId,String filename,String text){this(role,fileId,filename,text,List.of());}
        Doc{pageStarts=pageStarts==null?List.of():List.copyOf(pageStarts);}
    }
    /** 입력 묶음: 참고 자료(6종 중 있는 것), 검토 대상(MANUAL 먼저, 다음 PRODUCT_DESCRIPTION), 입력 지문 */
    private record Sources(List<Doc> references,List<Doc> targets,String digest) {
        long chars(){return references.stream().mapToLong(doc->doc.text().length()).sum();}
    }
    /** 검토 블록. blockId 는 M-n(사용자 매뉴얼) 또는 P-n(제품설명서) */
    record Block(String role,String blockId,String text) {}
    private record Input(UUID job,LocalDate asOf,int attempt,Sources sources) {}
    private record State(UUID file,String hash,String status,int attempt,LocalDate asOf,String error,boolean claudePending) {}
    /** options 가 있는 작업의 설정과 Claude 배치 상태. options 가 없는 예전 작업이면 null */
    private record Review(UUID submission,long member,ObjectNode options,String batch,String fingerprint) {}
    private record ClaudeEnd(String status,String error) {}
    private static class ProcessingFailure extends RuntimeException {
        final String code;
        ProcessingFailure(String code){this.code=code;}
    }

    public ManualReviewService(JdbcTemplate jdbc,ObjectMapper mapper,SubmissionRepository submissions,
            SubmissionPersistenceService persistence,PlatformTransactionManager manager,
            FunctionalMenuService menus,TestExecutionService executions,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}")String endpoint,
            @Value("${product-description.internal-token:}")String token,
            @Value("${MANUAL_REVIEW_REFERENCE_MAX_CHARS:300000}")int referenceMaxChars) {
        this.jdbc=jdbc;this.mapper=mapper;this.submissions=submissions;this.persistence=persistence;
        this.tx=new TransactionTemplate(manager);this.menus=menus;this.executions=executions;
        this.endpoint=endpoint;this.token=token;this.referenceMaxChars=referenceMaxChars;
    }
    @jakarta.annotation.PreDestroy public void close(){worker.shutdownNow();}
    @EventListener(ApplicationReadyEvent.class) public void recover(){
        var pending=jdbc.query("SELECT job_id,attempt,as_of FROM manual_review_jobs WHERE status IN ('RUNNING','PAUSING')",
            (rs,n)->new Input(rs.getObject(1,UUID.class),rs.getDate(3).toLocalDate(),rs.getInt(2),null));
        for(var in:pending){
            if(stopRemote(in))terminal(in,"INTERRUPTED","SERVER_RESTARTED");
            else pausing(in,"STOP_NOT_CONFIRMED");
        }
    }
    private void owner(UUID id,long member){
        var submission=submissions.findById(SubmissionId.of(id)).orElseThrow(()->new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
        if(submission.memberId().value()!=member)throw new CommonException(CommonErrorCode.ACCESS_DENIED);
    }
    private void configured(){
        URI uri=URI.create(endpoint);
        if(token.isBlank()||!"http".equals(uri.getScheme())||!Set.of("manual-review-service","localhost","127.0.0.1").contains(uri.getHost()))
            throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_UNAVAILABLE);
    }
    private JsonNode parse(String json){try{return mapper.readTree(json);}catch(Exception e){throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");}}
    static String sha256(String text){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    /**
     * 입력 조회: 읽을 수 있는 문서 전부(PARSED·글자 있음). 한 역할에 파일이 여럿이면(사용자용·관리자용 매뉴얼 등) 모두 쓴다.
     * 역할 순서, 같은 역할 안에서는 업로드 순서. 검토 대상이 없어도 돌려준다(목록이 비어 있을 뿐).
     * 지문은 규칙 버전·참고 자료(역할·file id·글자 SHA-256)·검토 대상으로 만든다.
     */
    private Sources loadSources(UUID id){
        var byRole=new EnumMap<SubmissionType,List<SubmittedDocument>>(SubmissionType.class);
        for(var document:persistence.findDocumentsBySubmissionId(SubmissionId.of(id))){
            if(document.status()==SubmissionStatus.PARSED&&document.extractedText()!=null&&!document.extractedText().isBlank())
                byRole.computeIfAbsent(document.role(),role->new ArrayList<>()).add(document);
        }
        var references=new ArrayList<Doc>();
        for(var documents:byRole.values())for(var document:documents)references.add(doc(document,List.of()));
        var pages=persistence.pageStarts(SubmissionId.of(id));
        var targets=new ArrayList<Doc>();
        for(var role:List.of(SubmissionType.MANUAL,SubmissionType.PRODUCT_DESCRIPTION))
            for(var document:byRole.getOrDefault(role,List.of()))targets.add(doc(document,pages.getOrDefault(document.fileId(),List.of())));
        return new Sources(references,targets,digest(references,targets));
    }
    private static Doc doc(SubmittedDocument document,List<Integer> pageStarts){
        String name=document.originalFilename()==null||document.originalFilename().isBlank()?document.role().name():document.originalFilename();
        return new Doc(document.role(),document.fileId(),name.length()>255?name.substring(0,255):name,document.extractedText(),pageStarts);
    }
    static String digest(List<Doc> references,List<Doc> targets){
        var text=new StringBuilder("rules=").append(BLOCK_RULES_VERSION).append('\n');
        for(var doc:references)text.append("R|").append(doc.role().name()).append('|').append(doc.fileId()).append('|').append(sha256(doc.text())).append('\n');
        for(var doc:targets)text.append("T|").append(doc.role().name()).append('|').append(doc.fileId()).append('|').append(sha256(doc.text())).append('\n');
        return sha256(text.toString());
    }
    /** 시작·이어하기용: 검토 대상이 있어야 하고, 참고 자료 글자 합계가 상한 이하여야 한다. 자르지 않는다 */
    private Sources requireSources(UUID id){
        var sources=loadSources(id);
        if(sources.targets().isEmpty())throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_TARGET_REQUIRED);
        if(sources.chars()>referenceMaxChars)
            throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_REFERENCE_TOO_LARGE,Map.<String,Object>of("maxChars",referenceMaxChars));
        return sources;
    }
    private static String names(List<Doc> targets){
        return String.join(" · ",targets.stream().map(Doc::filename).toList());
    }
    /**
     * 검토 대상 글자를 블록으로 나눈다. 같은 글자는 항상 같은 블록을 만든다(규칙: 빈 줄로 문단 구분, 한 문단의 줄을 이어 최대 1000자 블록으로 채움,
     * 1000자보다 긴 줄은 문장 경계 근처에서 자른다). 표·엑셀처럼 줄이 많은 글자도 같은 규칙이다.
     */
    static List<Block> blocks(List<Doc> targets){
        var out=new ArrayList<Block>();
        // 같은 역할의 파일이 여럿이면 번호를 이어 매긴다(M-1… 이 파일마다 겹치지 않게). 파일이 하나면 예전과 같다.
        var numbers=new java.util.HashMap<String,Integer>();
        for(var doc:targets){
            String prefix=doc.role()==SubmissionType.MANUAL?"M-":"P-";
            for(String text:textBlocks(doc.text()))out.add(new Block(doc.role().name(),prefix+numbers.merge(prefix,1,Integer::sum),text));
        }
        return out;
    }
    /** 블록이 들어 있는 파일과 쪽(PDF 만, 모르면 null) */
    record Location(UUID fileId,String filename,Integer page) {}
    /**
     * 블록 위치: blocks() 와 같은 순서·번호로 블록마다 파일과 쪽을 찾는다. 블록 글자는 줄바꿈·공백을 합친 것이므로
     * 공백을 뺀 글자로 원문에서 찾고(앞에서부터 차례로), 그 위치가 속한 쪽을 쪽 시작 위치로 정한다. 키는 "역할|블록 id".
     */
    static Map<String,Location> locations(List<Doc> targets){
        var out=new HashMap<String,Location>();
        var numbers=new HashMap<String,Integer>();
        for(var doc:targets){
            String prefix=doc.role()==SubmissionType.MANUAL?"M-":"P-";
            String text=doc.text();
            var flat=new StringBuilder();int[] origin=new int[text.length()];
            for(int i=0;i<text.length();i++)if(!Character.isWhitespace(text.charAt(i))){origin[flat.length()]=i;flat.append(text.charAt(i));}
            int cursor=0;
            for(String block:textBlocks(text)){
                String id=prefix+numbers.merge(prefix,1,Integer::sum);
                String key=block.replaceAll("\\s+","");
                String probe=key.substring(0,Math.min(40,key.length()));
                int found=probe.isEmpty()?-1:flat.indexOf(probe,cursor);
                Integer page=null;
                if(found>=0){cursor=found+1;page=pageOf(doc.pageStarts(),origin[found]);}
                out.put(doc.role().name()+"|"+id,new Location(doc.fileId(),doc.filename(),page));
            }
        }
        return out;
    }
    static Integer pageOf(List<Integer> starts,int offset){
        if(starts==null||starts.isEmpty())return null;
        int page=1;
        for(int i=0;i<starts.size();i++)if(starts.get(i)<=offset)page=i+1;else break;
        return page;
    }
    /** 인용이 든 검토 대상 파일과 쪽(공백 무시). 같은 종류 파일이 하나뿐이면 표시할 필요가 없어 null */
    static Location quoted(List<Doc> targets,String role,String quote){
        var files=targets.stream().filter(doc->doc.role().name().equals(role)).toList();
        String probe=quote.replaceAll("\\s+","");
        if(files.size()<2||probe.isEmpty())return null;
        for(var doc:files){
            String text=doc.text();
            var flat=new StringBuilder();int[] origin=new int[text.length()];
            for(int i=0;i<text.length();i++)if(!Character.isWhitespace(text.charAt(i))){origin[flat.length()]=i;flat.append(text.charAt(i));}
            int found=flat.indexOf(probe);
            if(found>=0)return new Location(doc.fileId(),doc.filename(),pageOf(doc.pageStarts(),origin[found]));
        }
        return null;
    }
    private static final java.util.regex.Pattern TARGET=java.util.regex.Pattern.compile("^\\[(사용자취급설명서|제품설명서) ([MP]-\\d+)\\]$");
    /**
     * 후보의 문서 근거에 파일 이름(filename)과 쪽(filePage)을 붙이고, 결함 대상 "[사용자취급설명서 M-12]" 을
     * "[사용자취급설명서 M-12 · 관리자 매뉴얼.pdf 3쪽]" 으로 바꾼다. id·matchKey 를 정한 뒤에 붙이므로 이전 판정 연결은 그대로다.
     */
    static void locate(ObjectNode candidate,Map<String,Location> where,List<Doc> files){
        for(var entry:candidate.path("evidence").path("document")){
            if(!(entry instanceof ObjectNode item))continue;
            // 참고 자료 인용(blockId 없음)이 검토 대상 종류면(매뉴얼 간 불일치의 다른 쪽) 인용이 든 파일을 찾는다
            var location=item.hasNonNull("blockId")?where.get(item.path("role").asText("")+"|"+item.path("blockId").asText(""))
                :quoted(files,item.path("role").asText(""),item.path("quote").asText(""));
            if(location==null)continue;
            item.put("filename",location.filename());
            if(location.page()!=null)item.put("filePage",location.page());
        }
        if(candidate.path("targets") instanceof ArrayNode targets){
            for(int i=0;i<targets.size();i++){
                var matcher=TARGET.matcher(targets.get(i).asText(""));
                if(!matcher.matches())continue;
                String role=matcher.group(1).equals("제품설명서")?"PRODUCT_DESCRIPTION":"MANUAL";
                var location=where.get(role+"|"+matcher.group(2));
                if(location==null)continue;
                targets.set(i,JsonNodeFactory.instance.textNode("["+matcher.group(1)+" "+matcher.group(2)+" · "+location.filename()
                    +(location.page()==null?"":" "+location.page()+"쪽")+"]"));
            }
        }
    }
    static List<String> textBlocks(String text){
        String normal=text.replace("\r\n","\n").replace('\r','\n');
        var out=new ArrayList<String>();
        var paragraph=new ArrayList<String>();
        for(String raw:normal.split("\n",-1)){
            String line=raw.strip();
            if(line.isEmpty()){flushParagraph(paragraph,out);paragraph=new ArrayList<>();}
            else paragraph.add(line);
        }
        flushParagraph(paragraph,out);
        return out;
    }
    /** 한 문단의 줄을 이어 붙여 최대 BLOCK_MAX 자 블록으로 채운다(줄 하나가 블록이 되면 긴 매뉴얼이 블록 수 상한을 넘는다). 긴 줄은 문장 경계에서 자른다 */
    private static void flushParagraph(List<String> lines,List<String> out){
        var current=new StringBuilder();
        for(String line:lines){
            for(String piece:splitLong(line)){
                if(current.length()>0&&current.length()+1+piece.length()>BLOCK_MAX){out.add(current.toString());current.setLength(0);}
                if(current.length()>0)current.append(' ');
                current.append(piece);
            }
        }
        if(current.length()>0)out.add(current.toString());
    }
    static List<String> splitLong(String text){
        var parts=new ArrayList<String>();
        String rest=text;
        while(rest.length()>BLOCK_MAX){
            int cut=BLOCK_MAX;
            for(int i=BLOCK_MAX;i>BLOCK_MAX/2;i--){
                char c=rest.charAt(i-1);
                if(c=='.'||c=='?'||c=='!'||c=='。'||c==' '){cut=i;break;}
            }
            parts.add(rest.substring(0,cut).strip());
            rest=rest.substring(cut).strip();
        }
        if(!rest.isEmpty())parts.add(rest);
        return parts;
    }
    private boolean resumable(String status,String error,boolean claudePending){
        return claudePending&&Set.of("PAUSED","INTERRUPTED","FAILED").contains(status)
            &&!Set.of("INPUT_CHANGED","CONTEXT_CHANGED","RESULT_TOO_LARGE","TEXT_TOO_LARGE","FINGERPRINT_CHANGED","CLAUDE_BATCH_TIMEOUT").contains(error==null?"":error);
    }
    private State state(UUID id,long member,UUID job,boolean lock){
        var rows=jdbc.query("SELECT *,"+CLAUDE_PENDING+" FROM manual_review_jobs WHERE job_id=? AND submission_id=? AND member_id=?"+(lock?" FOR UPDATE":""),
            (rs,n)->new State(rs.getObject("manual_file_id",UUID.class),rs.getString("document_hash"),rs.getString("status"),rs.getInt("attempt"),
                rs.getDate("as_of").toLocalDate(),rs.getString("error_code"),rs.getBoolean("claude_pending")),job,id,member);
        if(rows.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
        return rows.getFirst();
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
        value.put("resumable",resumable(status,rs.getString("error_code"),rs.getBoolean("claude_pending")));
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
        var current=loadSources(id);
        if(!current.targets().isEmpty())view.put("currentManualFileId",current.targets().getFirst().fileId().toString());
        view.set("currentTargets",documentList(current.targets(),false));
        view.set("currentReferences",documentList(current.references(),true));
        // 이 문서 세트 밖의 작업이 검토 서비스를 쓰고 있으면 시작 전에 미리 알린다(시작 버튼을 눌러야 알게 되지 않도록)
        var other=blocker(member);
        if(other!=null&&!id.toString().equals(other.get("activeSubmissionId")))view.set("activeElsewhere",mapper.valueToTree(other));
        else view.putNull("activeElsewhere");
        UUID job=selected!=null?selected:history.isEmpty()?null:UUID.fromString(history.getFirst().path("jobId").asText());
        if(job!=null){
            var details=jdbc.query("SELECT *,"+CLAUDE_PENDING+" FROM manual_review_jobs WHERE job_id=? AND submission_id=? AND member_id=?",(rs,n)->{
                var value=row(rs);if(rs.getString("output")!=null)value.set("output",parse(rs.getString("output")));
                // 입력 지문이 작업 때와 다르면 오래됨: 글자(검토 대상·참고 자료)가 바뀌었다는 뜻이다
                boolean stale=!current.digest().equals(rs.getString("document_hash"));
                value.put("stale",stale);if(stale)value.put("resumable",false);return value;
            },job,id,member);
            if(details.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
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
    private ArrayNode documentList(List<Doc> documents,boolean withChars){
        var array=mapper.createArrayNode();
        for(var doc:documents){
            var item=array.addObject().put("role",doc.role().name()).put("fileId",doc.fileId().toString()).put("filename",doc.filename());
            if(withChars)item.put("chars",doc.text().length());
        }
        return array;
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
    /** 통합 검토 시작. checks 가 없으면 기본 항목을 쓴다. 검토 대상(매뉴얼 또는 제품설명서)이 하나라도 있어야 한다 */
    public synchronized ObjectNode start(UUID id,long member,List<String> checks,UUID menuJobId,UUID executionRunId){
        return begin(id,member,checks,menuJobId,executionRunId);
    }
    private ObjectNode begin(UUID id,long member,List<String> checks,UUID menuJobId,UUID executionRunId){
        owner(id,member);configured();reclaimStalePausing();
        Input in=tx.execute(status->{
            submissions.findByIdForUpdate(SubmissionId.of(id)).orElseThrow(()->new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
            var sources=requireSources(id);
            requireAvailable();
            // 실행 중인 작업이 있으면 근거 조건보다 먼저 알려 준다(멈출 대상을 안내하는 기존 응답 유지)
            if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM manual_review_jobs WHERE status IN ('RUNNING','PAUSING'))",Boolean.class)))throw busy(member);
            ObjectNode options=options(id,member,checks,menuJobId,executionRunId,sources);
            var job=UUID.randomUUID();var asOf=LocalDate.now(ZoneId.of("Asia/Seoul"));
            int inserted=jdbc.update("""
                INSERT INTO manual_review_jobs(job_id,submission_id,member_id,manual_file_id,filename,document_hash,status,as_of,attempt_started_at,stage,options)
                VALUES(?,?,?,?,?,?,'RUNNING',?,now(),'PREPARING',?::jsonb) ON CONFLICT DO NOTHING
                """,job,id,member,sources.targets().getFirst().fileId(),names(sources.targets()),sources.digest(),asOf,options.toString());
            if(inserted==0)throw busy(member);
            return new Input(job,asOf,1,sources);
        });
        worker.submit(()->analyze(in));return get(id,member,in.job());
    }
    /**
     * 검토 항목·근거 대상을 확정한다. 조건이 부족하면 409 로 막고, 통과한 선택(수집·메뉴 revision·실행)과 입력 목록을 options 에 남긴다.
     */
    private ObjectNode options(UUID id,long member,List<String> requested,UUID menuJobId,UUID executionRunId,Sources sources){
        var checks=new LinkedHashSet<>(requested==null?DEFAULT_CHECKS:requested);
        if(checks.isEmpty()||!CHECKS.containsAll(checks))throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_CHECKS_INVALID);
        var options=mapper.createObjectNode();
        var list=options.putArray("checks");checks.forEach(list::add);
        // 입력 목록(글자는 저장하지 않는다). chars 는 참고 자료 글자 수
        var targets=options.putArray("targets");
        for(var doc:sources.targets())targets.addObject().put("role",doc.role().name()).put("fileId",doc.fileId().toString()).put("filename",doc.filename());
        var references=options.putArray("references");
        for(var doc:sources.references())references.addObject().put("role",doc.role().name()).put("fileId",doc.fileId().toString())
            .put("filename",doc.filename()).put("chars",doc.text().length());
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
            if(!resumable(saved.status(),saved.error(),saved.claudePending()))
                throw new CommonException(CommonErrorCode.STATE_CONFLICT);
            var sources=requireSources(id);
            // 입력 지문이 다르면(검토 대상·참고 자료 글자가 바뀜) 이어하지 않는다
            if(!sources.digest().equals(saved.hash()))throw new TestManagementException(TestManagementErrorCode.MANUAL_REVIEW_INPUT_CHANGED);
            requireAvailable();
            int updated=jdbc.update("""
                UPDATE manual_review_jobs SET status='RUNNING',attempt=attempt+1,stage='PREPARING',attempt_started_at=now(),finished_at=NULL,error_code=NULL,updated_at=now()
                WHERE job_id=? AND NOT EXISTS(SELECT 1 FROM manual_review_jobs WHERE status IN ('RUNNING','PAUSING') AND job_id<>?)
                """,job,job);
            if(updated!=1)throw busy(member);
            return new Input(job,saved.asOf(),saved.attempt()+1,sources);
        });}catch(DataIntegrityViolationException e){throw busy(member);}
        worker.submit(()->analyze(in));return get(id,member,job);
    }
    public ObjectNode pause(UUID id,long member,UUID job){
        owner(id,member);configured();
        var saved=tx.execute(status->{
            var current=state(id,member,job,true);
            if(!Set.of("RUNNING","PAUSING","PAUSED","INTERRUPTED").contains(current.status()))throw new CommonException(CommonErrorCode.STATE_CONFLICT);
            if(Set.of("RUNNING","PAUSING").contains(current.status()))pausing(new Input(job,current.asOf(),current.attempt(),null),null);
            return current;
        });
        if(Set.of("RUNNING","PAUSING").contains(saved.status())){
            var in=new Input(job,saved.asOf(),saved.attempt(),null);
            if(stopRemote(in))terminal(in,"PAUSED",null);else pausing(in,"STOP_NOT_CONFIRMED");
        }
        return get(id,member,job);
    }
    private boolean active(Input in){return jdbc.queryForObject("SELECT count(*) FROM manual_review_jobs WHERE job_id=? AND attempt=? AND status='RUNNING'",Integer.class,in.job(),in.attempt())==1;}
    private void stage(Input in,String stage){
        jdbc.update("UPDATE manual_review_jobs SET stage=?,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",stage,in.job(),in.attempt());
    }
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
            (rs,n)->Map.entry(new Input(rs.getObject(1,UUID.class),rs.getDate(3).toLocalDate(),rs.getInt(2),null),rs.getBoolean(4)),STOP_GIVE_UP.toSeconds());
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
    /** options 가 있는 통합 검토 작업의 설정·배치 상태. 예전 작업이면 null */
    private Review review(UUID job){
        var rows=jdbc.query("SELECT submission_id,member_id,options::text,claude_batch_id,claude_fingerprint FROM manual_review_jobs WHERE job_id=?",
            (rs,n)->new Review(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3)==null?null:(ObjectNode)parse(rs.getString(3)),rs.getString(4),rs.getString(5)),job);
        return rows.isEmpty()||rows.getFirst().options()==null?null:rows.getFirst();
    }
    /** 검토 서비스 호출(배치·지원 종료 검사). 실패는 검토 서비스 detail 의 코드만 남긴다(본문·응답은 저장하지 않는다) */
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
    /** 후보 id: "c-" + SHA-256(기준|근거 위치|정규화 인용|제목) 앞 20자 */
    static String candidateId(String criterion,String reference,String quote,String title){
        String normal=quote==null?"":quote.replaceAll("\\s+"," ").strip();
        return "c-"+sha256(criterion+"|"+reference+"|"+normal+"|"+title).substring(0,20);
    }
    /**
     * 같은 후보 판단 키: SHA-256(기준 + "|" + 정규화 대표 문구) 앞 24자. 대표 문구는 첫 문서 근거 인용, 문서 근거가 없으면 제목.
     * 블록 번호는 넣지 않는다(매뉴얼이 고쳐지면 번호가 밀린다). 정규화: NFC, 공백 연속은 한 칸, 앞뒤 공백 제거
     */
    static String matchKey(JsonNode c){
        JsonNode first=c.path("evidence").path("document").path(0);
        String text=first.isObject()?first.path("quote").asText(""):c.path("title").asText("");
        String normal=Normalizer.normalize(text,Normalizer.Form.NFC).replaceAll("\\s+"," ").strip();
        return sha256(c.path("criterionId").asText("")+"|"+normal).substring(0,24);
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
    /** 화면 기존 항목(page/quote/reason)을 채우고 id 를 확정한다. 첫 문서 근거에서 quote 를 가져온다(예전 page 근거는 page 도 가져온다) */
    private static void finish(ObjectNode c){
        JsonNode first=c.path("evidence").path("document").path(0);
        if(first.isMissingNode())first=c.path("evidence").path("documents").path(0);
        String reference="";
        if(first.isObject()){
            if(first.has("page"))c.put("page",first.path("page").asInt());else c.putNull("page");
            c.put("quote",first.path("quote").asText(""));
            reference=(first.has("page")?first.path("page").asInt()+":":first.path("role").asText("")+":")+first.path("blockId").asText("");
        }else{c.putNull("page");c.putNull("quote");}
        if(!c.hasNonNull("description"))c.put("description",c.path("reason").asText(c.path("title").asText("")));
        c.put("reason",c.path("description").asText(""));
        if(!c.hasNonNull("id"))c.put("id",candidateId(c.path("criterionId").asText(""),reference,c.path("quote").asText(""),c.path("title").asText("")));
    }
    private static String label(String role){
        return switch(role){
            case "MANUAL" -> "사용자취급설명서";
            case "PRODUCT_DESCRIPTION" -> "제품설명서";
            default -> role;
        };
    }
    /** 지원 종료(EOL) 후보: 원래 필드는 두고 출처·기준·대상·문서 근거(역할·블록·인용)를 더한다 */
    private static ObjectNode eolCandidate(JsonNode raw){
        var c=(ObjectNode)raw.deepCopy();
        String role=eolRole(raw);String blockId=eolBlock(raw);
        c.put("source","CODE").put("criterionId","D-DOC-19");
        c.putArray("targets").add("["+label(role)+" "+blockId+"]");
        var evidence=c.putObject("evidence");
        evidence.putArray("document").addObject().put("role",role).put("blockId",blockId).put("quote",c.path("quote").asText(""));
        evidence.putArray("screens");evidence.putArray("execution");
        finish(c);
        return c;
    }
    /** 검토 서비스의 EOL 후보 위치는 location{role,blockId} 이다(예전 응답 호환을 위해 최상위 값도 받는다) */
    private static String eolRole(JsonNode raw){return raw.path("location").path("role").asText(raw.path("role").asText(""));}
    private static String eolBlock(JsonNode raw){return raw.path("location").path("blockId").asText(raw.path("blockId").asText(""));}
    private static ObjectNode claudeCandidate(JsonNode raw){
        var c=(ObjectNode)raw.deepCopy();
        c.put("type","CLAUDE").put("source","CLAUDE").put("status","NEEDS_REVIEW");
        if(!c.has("targets"))c.putArray("targets");
        finish(c);
        return c;
    }
    /** Claude 맥락: 화면(DOC_MENU)·실행(DOC_EXECUTION)·이전 판정. 원본이 바뀌었으면 CONTEXT_CHANGED */
    private ObjectNode context(Review review,List<String> checks,ArrayNode previous){
        var context=mapper.createObjectNode();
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
    /** 지원 종료(EOL) 검사 본문: 검토 대상 블록만 보낸다(위치는 role·blockId) */
    private ObjectNode eolBody(LocalDate asOf,List<Block> blocks){
        var body=mapper.createObjectNode().put("asOf",asOf.toString());
        var array=body.putArray("blocks");
        for(var block:blocks)array.addObject().put("role",block.role()).put("blockId",block.blockId()).put("text",block.text());
        return body;
    }
    /** 04 TC 템플릿(menu-tc-v3)의 문서 체크리스트 항목. 검토 서비스 ChecklistItem 형식 */
    static ArrayNode checklistItems(ObjectMapper mapper){
        try(var stream=ManualReviewService.class.getResourceAsStream("/tc-templates/menu-tc-v3.json")){
            var groups=mapper.readTree(Objects.requireNonNull(stream)).path("groups");
            var items=mapper.createArrayNode();
            for(var role:List.of("PRODUCT_DESCRIPTION","MANUAL"))for(var rule:groups.path(CHECKLIST_GROUPS.get(role))){
                var example=rule.path("defectExample");
                String severity=example.path("severity").asText("").strip();
                items.addObject().put("id",rule.path("ruleId").asText()).put("role",role)
                    .put("item",cut(rule.path("scenario").asText("").strip(),1000)).put("condition",cut(rule.path("inputs").asText("").strip(),500))
                    .put("expected",cut(rule.path("expectedResult").asText("").strip(),500))
                    .put("defectSummary",cut(example.path("summary").asText("").replaceAll("\\s+"," ").strip(),200))
                    .put("severity",Set.of("H","M","L").contains(severity)?severity:"")
                    .put("defectContent",cut(example.path("content").asText("").strip(),1000))
                    .put("qualityCharacteristic",cut(rule.path("qualityCharacteristic").asText("").strip(),100));
            }
            return items;
        }catch(java.io.IOException failure){throw new IllegalStateException("Cannot load document checklist",failure);}
    }
    private static String cut(String value,int max){return value.length()>max?value.substring(0,max):value;}
    private static java.util.Map<SubmissionType,List<Doc>> byRole(List<Doc> docs){
        var out=new java.util.LinkedHashMap<SubmissionType,List<Doc>>();
        for(var doc:docs)out.computeIfAbsent(doc.role(),role->new ArrayList<>()).add(doc);
        return out;
    }
    private static String filenames(List<Doc> group){return cut(String.join(" · ",group.stream().map(Doc::filename).toList()),255);}
    private static String joined(List<Doc> group){
        var text=new StringBuilder();
        for(int i=0;i<group.size();i++){
            if(i>0)text.append("\n\n");
            text.append(RoleDocuments.header(i+1,group.size(),group.get(i).filename())).append('\n').append(group.get(i).text());
        }
        return text.toString();
    }
    /** 검토 대상이 없는 역할의 체크리스트 항목: Claude 에 보내지 않고 '문서 없음'으로 표시한다(제공 여부는 시험자가 판단) */
    private ArrayNode missingTargetChecklist(Input in){
        var present=new HashSet<String>();for(var doc:in.sources().targets())present.add(doc.role().name());
        var rows=mapper.createArrayNode();
        for(var item:checklistItems(mapper)){
            if(present.contains(item.path("role").asText()))continue;
            rows.addObject().put("id",item.path("id").asText()).put("role",item.path("role").asText()).put("item",item.path("item").asText())
                .put("defectSummary",item.path("defectSummary").asText()).put("severity",item.path("severity").asText())
                .put("verdict","TARGET_MISSING").put("reason","검토 대상 문서가 등록되지 않았습니다.").put("coverage","").put("note","").putArray("evidence");
        }
        return rows;
    }
    /** Claude 배치 본문: {jobId, attempt, checks, references, targets, context, checklist} */
    private ObjectNode claudeBody(Input in,Review review,List<String> checks,List<Block> blocks,ArrayNode previous){
        var body=mapper.createObjectNode().put("jobId",in.job().toString()).put("attempt",in.attempt());
        body.set("checks",mapper.valueToTree(checks));
        // 검토 서비스는 역할마다 한 건을 받는다. 같은 역할의 파일이 여럿이면 이름은 ' · '로, 참고 글자는 파일 머리글을 붙여 잇는다.
        var references=body.putArray("references");
        for(var group:byRole(in.sources().references()).values())references.addObject().put("role",group.getFirst().role().name())
            .put("filename",filenames(group)).put("text",group.size()==1?group.getFirst().text():joined(group));
        var targets=body.putArray("targets");
        for(var group:byRole(in.sources().targets()).values()){
            String role=group.getFirst().role().name();
            var item=targets.addObject().put("role",role).put("filename",filenames(group));
            var list=item.putArray("blocks");
            for(var block:blocks)if(block.role().equals(role))list.addObject().put("blockId",block.blockId()).put("text",block.text());
        }
        body.set("context",context(review,checks,previous));
        if(checks.contains("CHECKLIST"))body.set("checklist",checklistItems(mapper));
        return body;
    }
    /** 대기 상태를 기록하고 배치가 끝날 때까지 30초 간격으로 조회한다. 일시정지·attempt 교체는 false */
    private boolean awaitEnded(Input in,String batch,Instant submittedAt)throws Exception{
        stage(in,"CLAUDE_WAITING");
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
    private ClaudeEnd claude(Input in,Review review,List<Block> blocks,List<ObjectNode> eol,ObjectNode output)throws Exception{
        var checks=new ArrayList<String>();review.options().path("checks").forEach(c->checks.add(c.asText()));
        boolean claudeNeeded=checks.stream().anyMatch(CLAUDE_CHECKS::contains);
        String batch=review.batch(),fingerprint=review.fingerprint();
        JsonNode chunks=mapper.createArrayNode(),verified=null;
        if(claudeNeeded){
            // 이전 판정은 제출 때 한 번 정해 options 에 남긴다. 이어하기에서 다시 조회하면 사용자가 판정을 바꾼 것만으로 CONTEXT_CHANGED 가 난다
            // 텍스트로 저장한다: JSONB 는 키 순서를 바꿔서 지문이 달라지기 때문
            ArrayNode previous=batch==null?priorContext(review.submission(),in.job())
                :(ArrayNode)parse(review.options().path("previousDecisions").asText("[]"));
            var body=claudeBody(in,review,checks,blocks,previous);
            var forDigest=body.deepCopy();forDigest.remove("attempt");
            String digest=sha256(forDigest.toString());
            Instant submittedAt;
            if(batch==null){
                if(!active(in))return null;
                stage(in,"CLAUDE_SUBMITTING");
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
            stage(in,"CLAUDE_VERIFYING");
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
        // 후보 합치기: 지원 종료(EOL) 후보 + Claude 후보. id 가 같으면 먼저 온 것
        var all=new ArrayList<ObjectNode>(eol);
        if(verified!=null)for(var candidate:verified.path("candidates"))all.add(claudeCandidate(candidate));
        var unique=new LinkedHashMap<String,ObjectNode>();
        for(var candidate:all)unique.putIfAbsent(candidate.path("id").asText(),candidate);
        // 같은 후보의 이전 판정(다른 작업). 표시만 하고 판정을 옮기지는 않는다. 결과는 이 시점의 기준으로 고정된다
        var prior=priorDecisions(review.submission(),in.job());
        var list=mapper.createArrayNode();
        var where=locations(in.sources().targets());
        for(var candidate:unique.values()){
            String key=matchKey(candidate);
            candidate.put("matchKey",key);
            locate(candidate,where,in.sources().targets());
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
        if(checks.contains("CHECKLIST")){
            // 항목별 판정표. 검토 대상이 없는 문서의 항목은 '문서 없음'으로 덧붙인다
            var table=mapper.createArrayNode();
            JsonNode judged=verified==null?null:verified.path("checklist");
            if(judged!=null&&judged.isArray())table.addAll((ArrayNode)judged);
            table.addAll(missingTargetChecklist(in));
            output.set("checklist",table);
        }
        var options=review.options().deepCopy();options.remove(List.of("inputDigest","claudeSubmittedAt","chunks","previousDecisions"));
        output.set("candidates",list);output.set("claude",claude);output.set("options",options);output.put("status",status);
        if(output.toString().getBytes(StandardCharsets.UTF_8).length>10*1024*1024)throw new ProcessingFailure("RESULT_TOO_LARGE");
        if(jdbc.update("UPDATE manual_review_jobs SET output=?::jsonb,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",output.toString(),in.job(),in.attempt())!=1)return null;
        return new ClaudeEnd(status,error);
    }
    /**
     * 통합 검토 한 번: PREPARING(블록) → EOL → Claude 배치. 단계 이름을 진행 표시로 쓴다(페이지 진행률은 없다).
     * 일시정지·attempt 교체로 넘어간 경우에는 끝내지 않는다.
     */
    private void analyze(Input in){
        String failure=null;
        try{
            if(!active(in))return;
            var review=review(in.job());
            if(review==null)throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
            stage(in,"PREPARING");
            var blocks=blocks(in.sources().targets());
            var output=mapper.createObjectNode().put("asOf",in.asOf().toString()).put("status","COMPLETED");
            output.put("blockCount",blocks.size()).put("rulesVersion",BLOCK_RULES_VERSION);
            output.putArray("warnings");
            var checks=new ArrayList<String>();review.options().path("checks").forEach(c->checks.add(c.asText()));
            var eol=new ArrayList<ObjectNode>();
            if(checks.contains("EOL")){
                stage(in,"EOL");
                var found=defect("POST","/eol/check",eolBody(in.asOf(),blocks),120);
                if(!found.path("candidates").isArray())throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
                var known=new HashSet<String>();for(var block:blocks)known.add(block.role()+"|"+block.blockId());
                for(var candidate:found.path("candidates")){
                    // 블록 위치가 검토 대상 블록에 없는 후보는 근거가 없으므로 버린다
                    if(!known.contains(eolRole(candidate)+"|"+eolBlock(candidate)))continue;
                    eol.add(eolCandidate(candidate));
                }
            }
            if(!active(in))return;
            var end=claude(in,review,blocks,eol,output);
            // null 이면 일시정지·attempt 교체로 이미 넘어간 것이므로 끝내지 않는다
            if(end!=null)terminal(in,end.status(),end.error());
        }catch(InterruptedException e){Thread.currentThread().interrupt();failure="INTERRUPTED";}
        catch(ProcessingFailure e){failure=e.code;}
        catch(Exception e){failure="OCR_OR_LLM_UNAVAILABLE";}
        finally{
            boolean stopped=stopRemote(in);
            if(failure!=null){if(stopped)terminal(in,"FAILED",failure);else pausing(in,"STOP_NOT_CONFIRMED");}
        }
    }
}
