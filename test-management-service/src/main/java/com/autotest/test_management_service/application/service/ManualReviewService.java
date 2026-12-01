package com.autotest.test_management_service.application.service;

import com.autotest.common_lib.exception.*;
import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.autotest.test_management_service.domain.submission.*;
import com.autotest.test_management_service.exception.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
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
    private static final int MAX_BYTES=50*1024*1024;
    /** 중단 확인을 받지 못한 PAUSING 작업을 이 시간이 지나면 포기한다. 작업 1개가 전체 매뉴얼 검토를 막지 않게 한다 */
    static final Duration STOP_GIVE_UP=Duration.ofMinutes(15);
    /** 검토 서비스 중단 요청 결과. 연결 자체가 안 되면 그쪽에서 처리 중인 작업도 없다 */
    enum Stop { STOPPED, UNREACHABLE, UNCONFIRMED }
    private static final String META="job_id,manual_file_id,filename,status,created_at,updated_at,as_of,error_code,attempt,total_pages,current_page,completed_pages,stage,processor_version,elapsed_ms,attempt_started_at,finished_at";
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SubmissionRepository submissions;
    private final SubmissionPersistenceService persistence;
    private final FileStoragePort storage;
    private final TransactionTemplate tx;
    private final String endpoint,token;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final HttpClient http=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private record Input(UUID job,byte[] bytes,LocalDate asOf,int attempt) {}
    private record State(UUID file,String hash,String status,int attempt,LocalDate asOf,String processor,int total,int completed,String error) {}
    private static class ProcessingFailure extends RuntimeException {
        final String code;
        ProcessingFailure(String code){this.code=code;}
    }

    public ManualReviewService(JdbcTemplate jdbc,ObjectMapper mapper,SubmissionRepository submissions,
            SubmissionPersistenceService persistence,FileStoragePort storage,PlatformTransactionManager manager,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}")String endpoint,
            @Value("${product-description.internal-token:}")String token) {
        this.jdbc=jdbc;this.mapper=mapper;this.submissions=submissions;this.persistence=persistence;
        this.storage=storage;this.tx=new TransactionTemplate(manager);this.endpoint=endpoint;this.token=token;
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
        var rows=jdbc.query("SELECT * FROM manual_review_jobs WHERE job_id=? AND submission_id=? AND member_id=?"+(lock?" FOR UPDATE":""),
            (rs,n)->new State(rs.getObject("manual_file_id",UUID.class),rs.getString("document_hash"),rs.getString("status"),rs.getInt("attempt"),
                rs.getDate("as_of").toLocalDate(),rs.getString("processor_version"),rs.getInt("total_pages"),rs.getInt("completed_pages"),rs.getString("error_code")),job,id,member);
        if(rows.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
        return rows.getFirst();
    }
    private boolean resumable(String status,String processor,int total,int complete,String error){
        return (Set.of("PAUSED","INTERRUPTED","FAILED").contains(status)||("PARTIAL".equals(status)&&processor!=null))
            &&(total==0||complete<total)&&!Set.of("INPUT_CHANGED","CONTEXT_CHANGED","RESULT_TOO_LARGE","TEXT_TOO_LARGE").contains(error==null?"":error);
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
        value.put("resumable",resumable(status,rs.getString("processor_version"),rs.getInt("total_pages"),rs.getInt("completed_pages"),rs.getString("error_code")));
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
        var history=jdbc.query("SELECT "+META+" FROM manual_review_jobs WHERE submission_id=? AND member_id=? ORDER BY CASE WHEN status IN ('RUNNING','PAUSING') THEN 0 ELSE 1 END,updated_at DESC,created_at DESC LIMIT 20",(rs,n)->row(rs),id,member);
        var view=mapper.createObjectNode();view.set("history",mapper.valueToTree(history));view.putNull("job");
        var doc=manual(id);if(doc!=null)view.put("currentManualFileId",doc.fileId().toString());
        // 이 문서 세트 밖의 작업이 검토 서비스를 쓰고 있으면 시작 전에 미리 알린다(시작 버튼을 눌러야 알게 되지 않도록)
        var other=blocker(member);
        if(other!=null&&!id.toString().equals(other.get("activeSubmissionId")))view.set("activeElsewhere",mapper.valueToTree(other));
        else view.putNull("activeElsewhere");
        UUID job=selected!=null?selected:history.isEmpty()?null:UUID.fromString(history.getFirst().path("jobId").asText());
        if(job!=null){
            var details=jdbc.query("SELECT * FROM manual_review_jobs WHERE job_id=? AND submission_id=? AND member_id=?",(rs,n)->{
                var value=row(rs);if(rs.getString("output")!=null)value.set("output",parse(rs.getString("output")));
                boolean stale=doc==null||!doc.fileId().toString().equals(value.path("manualFileId").asText());
                value.put("stale",stale);if(stale)value.put("resumable",false);return value;
            },job,id,member);
            if(details.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
            var checkpoints=jdbc.query("SELECT page_no,complete,updated_at FROM manual_review_pages WHERE job_id=? ORDER BY page_no",(rs,n)->mapper.createObjectNode()
                .put("page",rs.getInt(1)).put("complete",rs.getBoolean(2)).put("updatedAt",rs.getTimestamp(3).toInstant().toString()),job);
            details.getFirst().set("checkpoints",mapper.valueToTree(checkpoints));
            var decisions=mapper.createObjectNode();
            jdbc.query("SELECT candidate_id,decision,note,decided_at FROM manual_review_decisions WHERE job_id=? ORDER BY candidate_id",rs->{
                decisions.putObject(rs.getString(1)).put("decision",rs.getString(2)).put("note",rs.getString(3)).put("decidedAt",rs.getTimestamp(4).toInstant().toString());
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
        owner(id,member);
        state(id,member,job,false);
        if(!hasCandidate(job,candidate))throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
        if(!Set.of("CONFIRMED","DISMISSED").contains(decision==null?"":decision)||(note!=null&&note.length()>500))throw new CommonException(CommonErrorCode.INVALID_INPUT_VALUE);
        jdbc.update("INSERT INTO manual_review_decisions(job_id,candidate_id,decision,note) VALUES(?,?,?,?) ON CONFLICT(job_id,candidate_id) DO UPDATE SET decision=EXCLUDED.decision,note=EXCLUDED.note,decided_at=now()",
            job,candidate,decision,note==null||note.isBlank()?null:note.strip());
        return get(id,member,job);
    }
    public ObjectNode clearDecision(UUID id,long member,UUID job,String candidate){
        owner(id,member);
        state(id,member,job,false);
        jdbc.update("DELETE FROM manual_review_decisions WHERE job_id=? AND candidate_id=?",job,candidate);
        return get(id,member,job);
    }
    public synchronized ObjectNode start(UUID id,long member){
        owner(id,member);configured();reclaimStalePausing();
        Input in=tx.execute(status->{
            submissions.findByIdForUpdate(SubmissionId.of(id)).orElseThrow(()->new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
            var doc=manual(id);validateManual(doc);byte[] pdf=bytes(doc);requireAvailable();var job=UUID.randomUUID();var asOf=LocalDate.now(ZoneId.of("Asia/Seoul"));
            int inserted=jdbc.update("""
                INSERT INTO manual_review_jobs(job_id,submission_id,member_id,manual_file_id,filename,document_hash,status,as_of,attempt_started_at,stage)
                VALUES(?,?,?,?,?,?,'RUNNING',?,now(),'COUNTING') ON CONFLICT DO NOTHING
                """,job,id,member,doc.fileId(),doc.originalFilename(),hash(pdf),asOf);
            if(inserted==0)throw busy(member);
            return new Input(job,pdf,asOf,1);
        });
        worker.submit(()->analyze(in));return get(id,member,in.job());
    }
    public synchronized ObjectNode resume(UUID id,long member,UUID job){
        owner(id,member);configured();reclaimStalePausing();
        Input in;
        try{in=tx.execute(status->{
            var saved=state(id,member,job,true);
            if(!resumable(saved.status(),saved.processor(),saved.total(),saved.completed(),saved.error()))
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
    private JsonNode page(Input in,int page,long deadline)throws Exception{
        var body=mapper.createObjectNode().put("asOf",in.asOf().toString());
        long remaining=Math.max(1,TimeUnit.NANOSECONDS.toSeconds(deadline-System.nanoTime()));
        var future=http.sendAsync(request("POST",path(in)+"/pages/"+page,body,remaining),HttpResponse.BodyHandlers.ofString());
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
    private void checkpoint(Input in,int page,int total,JsonNode result){
        if(result.path("page").asInt()!=page||result.path("pageCount").asInt()!=total||!result.path("candidates").isArray()
                ||!Set.of("COMPLETED","PARTIAL").contains(result.path("status").asText()))throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
        for(var candidate:result.path("candidates"))if(candidate.path("page").asInt()!=page||!"NEEDS_REVIEW".equals(candidate.path("status").asText()))throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
        tx.executeWithoutResult(status->{
            jdbc.queryForObject("SELECT attempt FROM manual_review_jobs WHERE job_id=? FOR UPDATE",Integer.class,in.job());
            if(!active(in))return;
            boolean complete=result.path("failedChunks").asInt()==0&&result.path("emptyPages").isEmpty();
            jdbc.update("""
                INSERT INTO manual_review_pages(job_id,page_no,complete,output) VALUES(?,?,?,?::jsonb)
                ON CONFLICT(job_id,page_no) DO UPDATE SET complete=EXCLUDED.complete,output=EXCLUDED.output,updated_at=now()
                """,in.job(),page,complete,result.toString());
            var out=aggregate(in.job(),total,in.asOf());
            int count=jdbc.queryForObject("SELECT count(*) FROM manual_review_pages WHERE job_id=? AND complete",Integer.class,in.job());
            jdbc.update("UPDATE manual_review_jobs SET completed_pages=?,output=?::jsonb,updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",count,out.toString(),in.job(),in.attempt());
        });
    }
    private void analyze(Input in){
        String failure=null;
        try{
            if(!active(in))return;
            var body=mapper.createObjectNode().put("pdfBase64",Base64.getEncoder().encodeToString(in.bytes())).put("asOf",in.asOf().toString());
            var prepared=remote("POST",path(in)+"/prepare",body,60);
            int total=prepared.path("totalPages").asInt();String version=prepared.path("processorVersion").asText();
            if(total<1||total>300||version.isBlank())throw new ProcessingFailure("INVALID_PROCESSOR_RESULT");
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
                var result=page(in,current,deadline);
                if(result==null)return;
                checkpoint(in,current,total,result);
            }
            if(active(in)){
                jdbc.update("UPDATE manual_review_jobs SET stage='FINALIZING',updated_at=now() WHERE job_id=? AND attempt=? AND status='RUNNING'",in.job(),in.attempt());
                if(!stopRemote(in)){pausing(in,"STOP_NOT_CONFIRMED");return;}
                var output=aggregate(in.job(),total,in.asOf());
                terminal(in,output.path("status").asText(),null);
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
