package com.autotest.test_management_service.application.service;

import com.autotest.common_lib.exception.CommonErrorCode;
import com.autotest.common_lib.exception.CommonException;
import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionStatus;
import com.autotest.test_management_service.domain.submission.SubmissionRepository;
import com.autotest.test_management_service.domain.submission.SubmissionType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/**
 * 08 회귀 시험(docs/manual-defect/REGRESSION.md).
 * <ol>
 * <li>결함리포트 업로드 → 글자 추출(01과 같은 파서) → manual-review-service /regression/reports 로 결함 분해(비동기) →
 *     시험원이 표를 확인·수정해 저장하면 결함 대장(regression_defects)에 들어간다. 같은 결함 번호는 차수 이력으로 이어 붙인다.</li>
 * <li>패치 문서(매뉴얼·제품설명서) 업로드 → 새 판으로 쌓음 → 이전 판(직전 패치 판, 없으면 01 문서)과 결함 대장으로
 *     /regression/document-checks 대조(비동기). 결과는 제안이며 확정은 다음 차수 리포트에서 시험원이 한다.</li>
 * </ol>
 * 문단은 06과 같은 규칙(ManualReviewService.textBlocks)으로 나눈다. 01 문서(submission_files)는 바꾸지 않는다.
 */
@Service
public class RegressionService {
    private static final Logger logger=LoggerFactory.getLogger(RegressionService.class);
    static final Set<String> TARGETS=Set.of("PROGRAM","MANUAL","PRODUCT_DESCRIPTION","MISMATCH","UNKNOWN");
    static final Set<String> VENDOR=Set.of("FIXED","WILL_FIX","WONT_FIX","DISPUTED","NO_RESPONSE");
    static final Set<String> DOC_ROLES=Set.of("MANUAL","PRODUCT_DESCRIPTION");
    static final int MAX_REPORT_CHARS=400_000, MAX_DOC_CHARS=1_500_000, MAX_DEFECTS=300;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SubmissionRepository submissions;
    private final SubmissionPersistenceService persistence;
    private final SubmissionService uploads;
    private final TransactionTemplate tx;
    private final String endpoint, token;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    /** Claude 호출은 한 번에 하나씩(리포트 분해·대조 모두 Opus 긴 입력) */
    private final ExecutorService worker=Executors.newSingleThreadExecutor();

    public RegressionService(JdbcTemplate jdbc,ObjectMapper mapper,SubmissionRepository submissions,SubmissionPersistenceService persistence,
            SubmissionService uploads,PlatformTransactionManager manager,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}")String endpoint,
            @Value("${product-description.internal-token:}")String token){
        this.jdbc=jdbc;this.mapper=mapper;this.submissions=submissions;this.persistence=persistence;this.uploads=uploads;
        this.tx=new TransactionTemplate(manager);this.endpoint=endpoint.replaceAll("/+$","");this.token=token;
    }
    @PostConstruct void recover(){
        try{
            jdbc.update("UPDATE regression_reports SET status='FAILED',error_code='SERVER_RESTARTED',updated_at=now() WHERE status='RUNNING'");
            jdbc.update("UPDATE regression_checks SET status='FAILED',error_code='SERVER_RESTARTED',updated_at=now() WHERE status='RUNNING'");
        }catch(Exception ignored){}
    }
    @PreDestroy void close(){worker.shutdownNow();}

    private static ProductDescriptionException error(HttpStatus status,String code,String message){return new ProductDescriptionException(status,code,message);}
    private void owner(UUID id,long member){
        var submission=submissions.findById(SubmissionId.of(id)).orElseThrow(()->new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
        if(submission.memberId().value()!=member)throw new CommonException(CommonErrorCode.ACCESS_DENIED);
    }
    boolean configured(){
        try{URI uri=URI.create(endpoint);return !token.isBlank()&&"http".equals(uri.getScheme())&&Set.of("manual-review-service","localhost","127.0.0.1").contains(uri.getHost());}
        catch(Exception invalid){return false;}
    }
    private void requireConfigured(){
        if(!configured())throw error(HttpStatus.SERVICE_UNAVAILABLE,"REGRESSION_NOT_CONFIGURED","매뉴얼 검토 서비스(Claude)가 설정되지 않았습니다.");
    }
    private SubmissionService.ExtractedUpload extract(MultipartFile file,int maxChars){
        SubmissionService.ExtractedUpload upload;
        try{upload=uploads.extractUpload(file);}
        catch(IllegalArgumentException failure){throw error(HttpStatus.UNPROCESSABLE_ENTITY,"REGRESSION_EXTRACT_FAILED",failure.getMessage());}
        if(upload.text().length()>maxChars)throw error(HttpStatus.UNPROCESSABLE_ENTITY,"REGRESSION_TEXT_TOO_LARGE","문서 글자가 너무 많습니다("+maxChars+"자 이하).");
        return upload;
    }
    private static String cut(String value,int max){return value==null?"":value.length()>max?value.substring(0,max):value;}
    private JsonNode read(String json){try{return mapper.readTree(json==null?"{}":json);}catch(Exception e){return mapper.createObjectNode();}}

    // ------------------------------------------------------------ 조회

    public ObjectNode view(UUID id,long member){
        owner(id,member);
        var out=mapper.createObjectNode().put("configured",configured());
        out.set("reports",mapper.valueToTree(jdbc.query(
            "SELECT report_id,round,filename,status,error_code,proposal::text,created_at FROM regression_reports WHERE submission_id=? ORDER BY created_at DESC LIMIT 30",(rs,n)->{
                var row=mapper.createObjectNode().put("reportId",rs.getString(1)).put("round",rs.getInt(2)).put("filename",rs.getString(3))
                    .put("status",rs.getString(4)).put("errorCode",rs.getString(5)).put("createdAt",rs.getTimestamp(7).toInstant().toString());
                row.set("proposal",read(rs.getString(6)));return row;},id)));
        out.set("defects",mapper.valueToTree(defects(id)));
        out.set("artifacts",mapper.valueToTree(jdbc.query(
            "SELECT a.artifact_id,a.role,a.version,a.filename,a.created_at,length(a.extracted_text),a.source_file_id,f.original_filename FROM regression_artifacts a "
            +"LEFT JOIN submission_files f ON f.file_id=a.source_file_id WHERE a.submission_id=? ORDER BY a.role,f.uploaded_at,a.version",(rs,n)->
                mapper.createObjectNode().put("artifactId",rs.getString(1)).put("role",rs.getString(2)).put("version",rs.getInt(3))
                    .put("filename",rs.getString(4)).put("createdAt",rs.getTimestamp(5).toInstant().toString()).put("chars",rs.getInt(6))
                    .put("sourceFileId",rs.getString(7)).put("sourceFilename",rs.getString(8)),id)));
        // 패치 판을 올릴 때 고를 01 문서 파일(매뉴얼·제품설명서가 여러 파일이면 파일마다 판을 센다)
        var sources=mapper.createArrayNode();
        for(var document:baseFiles(id,null))sources.addObject().put("fileId",document.fileId().toString()).put("role",document.role().name())
            .put("filename",document.originalFilename());
        out.set("sourceFiles",sources);
        out.set("checks",mapper.valueToTree(jdbc.query(
            "SELECT c.check_id,c.artifact_id,a.role,a.version,a.filename,c.previous_label,c.status,c.error_code,c.result::text,c.created_at FROM regression_checks c JOIN regression_artifacts a ON a.artifact_id=c.artifact_id WHERE c.submission_id=? ORDER BY c.created_at DESC LIMIT 20",(rs,n)->{
                var row=mapper.createObjectNode().put("checkId",rs.getString(1)).put("artifactId",rs.getString(2)).put("role",rs.getString(3)).put("version",rs.getInt(4))
                    .put("filename",rs.getString(5)).put("previousLabel",rs.getString(6)).put("status",rs.getString(7)).put("errorCode",rs.getString(8))
                    .put("createdAt",rs.getTimestamp(10).toInstant().toString());
                row.set("result",read(rs.getString(9)));return row;},id)));
        return out;
    }
    private List<ObjectNode> defects(UUID id){
        return jdbc.query("SELECT defect_id,target,location,title,description,expected,document_quote,severity,latest_round,vendor_status,vendor_response,history::text FROM regression_defects WHERE submission_id=? ORDER BY created_at,defect_id",(rs,n)->{
            var row=mapper.createObjectNode().put("defectId",rs.getString(1)).put("target",rs.getString(2)).put("location",rs.getString(3)).put("title",rs.getString(4))
                .put("description",rs.getString(5)).put("expected",rs.getString(6)).put("documentQuote",rs.getString(7)).put("severity",rs.getString(8))
                .put("latestRound",rs.getInt(9)).put("vendorStatus",rs.getString(10)).put("vendorResponse",rs.getString(11));
            row.set("history",read(rs.getString(12)));return row;},id);
    }

    // ------------------------------------------------------------ 1. 결함리포트

    public ObjectNode uploadReport(UUID id,long member,MultipartFile file,int round){
        owner(id,member);requireConfigured();
        if(round<1||round>20)throw error(HttpStatus.BAD_REQUEST,"REGRESSION_ROUND_INVALID","차수는 1~20입니다.");
        var upload=extract(file,MAX_REPORT_CHARS);
        UUID report=UUID.randomUUID();
        jdbc.update("INSERT INTO regression_reports(report_id,submission_id,member_id,round,filename,stored_path,extracted_text,status) VALUES(?,?,?,?,?,?,?,'RUNNING')",
            report,id,member,round,cut(upload.filename(),255),upload.storedPath().value(),upload.text());
        var body=mapper.createObjectNode().put("filename",cut(upload.filename(),255)).put("round",round).put("text",upload.text());
        worker.submit(()->parseReport(report,body));
        return mapper.createObjectNode().put("reportId",report.toString()).put("status","RUNNING");
    }
    void parseReport(UUID report,ObjectNode body){
        try{
            var answer=post("/regression/reports",body,900);
            jdbc.update("UPDATE regression_reports SET status='PARSED',proposal=?::jsonb,updated_at=now() WHERE report_id=? AND status='RUNNING'",answer.toString(),report);
        }catch(RemoteFailure failure){
            jdbc.update("UPDATE regression_reports SET status='FAILED',error_code=?,updated_at=now() WHERE report_id=? AND status='RUNNING'",failure.code,report);
        }
    }

    /** 시험원이 확인·수정한 결함 목록을 대장에 넣는다. 같은 번호가 있으면 내용·업체 응답을 이번 차수로 바꾸고 이력에 한 줄 보탠다. */
    public ObjectNode confirmReport(UUID id,long member,UUID report,JsonNode defects){
        owner(id,member);
        var rows=jdbc.query("SELECT round,status FROM regression_reports WHERE report_id=? AND submission_id=?",(rs,n)->new Object[]{rs.getInt(1),rs.getString(2)},report,id);
        if(rows.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
        int round=(Integer)rows.getFirst()[0];
        if(!Set.of("PARSED","CONFIRMED").contains((String)rows.getFirst()[1]))throw error(HttpStatus.CONFLICT,"REGRESSION_REPORT_NOT_READY","결함 분해가 끝난 리포트만 저장할 수 있습니다.");
        var clean=cleanDefects(defects);
        tx.executeWithoutResult(status->{
            for(var d:clean){
                var entry=mapper.createObjectNode().put("round",round).put("reportId",report.toString()).put("vendorStatus",d.path("vendorStatus").asText())
                    .put("vendorResponse",d.path("vendorResponse").asText());
                var history=mapper.createArrayNode().add(entry).toString();
                jdbc.update("""
                    INSERT INTO regression_defects(submission_id,defect_id,member_id,target,location,title,description,expected,document_quote,severity,latest_round,vendor_status,vendor_response,history)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
                    ON CONFLICT(submission_id,defect_id) DO UPDATE SET target=EXCLUDED.target,location=EXCLUDED.location,title=EXCLUDED.title,description=EXCLUDED.description,
                      expected=EXCLUDED.expected,document_quote=EXCLUDED.document_quote,severity=EXCLUDED.severity,
                      latest_round=GREATEST(regression_defects.latest_round,EXCLUDED.latest_round),
                      vendor_status=CASE WHEN EXCLUDED.latest_round>=regression_defects.latest_round THEN EXCLUDED.vendor_status ELSE regression_defects.vendor_status END,
                      vendor_response=CASE WHEN EXCLUDED.latest_round>=regression_defects.latest_round THEN EXCLUDED.vendor_response ELSE regression_defects.vendor_response END,
                      history=(SELECT COALESCE(jsonb_agg(h),'[]'::jsonb) FROM jsonb_array_elements(regression_defects.history) h WHERE h->>'reportId'<>?)||EXCLUDED.history,
                      updated_at=now()
                    """,id,d.path("defectId").asText(),member,d.path("target").asText(),d.path("location").asText(),d.path("title").asText(),d.path("description").asText(),
                    d.path("expected").asText(),d.path("documentQuote").asText(),d.path("severity").asText(),round,d.path("vendorStatus").asText(),d.path("vendorResponse").asText(),
                    history,report.toString());
            }
            jdbc.update("UPDATE regression_reports SET status='CONFIRMED',updated_at=now() WHERE report_id=?",report);
        });
        return view(id,member);
    }
    List<ObjectNode> cleanDefects(JsonNode defects){
        if(defects==null||!defects.isArray()||defects.size()>MAX_DEFECTS)throw error(HttpStatus.BAD_REQUEST,"REGRESSION_DEFECTS_INVALID","결함 목록을 확인해 주세요.");
        var seen=new HashSet<String>();var out=new ArrayList<ObjectNode>();
        for(var d:defects){
            String defectId=cut(d.path("defectId").asText("").strip(),64);
            if(defectId.isEmpty()||!seen.add(defectId))throw error(HttpStatus.BAD_REQUEST,"REGRESSION_DEFECT_ID_INVALID","결함 번호가 비었거나 겹칩니다: "+cut(defectId,64));
            String target=d.path("target").asText(),vendor=d.path("vendorStatus").asText();
            out.add(mapper.createObjectNode().put("defectId",defectId).put("target",TARGETS.contains(target)?target:"UNKNOWN")
                .put("location",cut(d.path("location").asText(),300)).put("title",cut(d.path("title").asText(),300))
                .put("description",cut(d.path("description").asText(),3000)).put("expected",cut(d.path("expected").asText(),2000))
                .put("documentQuote",cut(d.path("documentQuote").asText(),300)).put("severity",cut(d.path("severity").asText(),40))
                .put("vendorStatus",VENDOR.contains(vendor)?vendor:"NO_RESPONSE").put("vendorResponse",cut(d.path("vendorResponse").asText(),2000)));
        }
        return out;
    }

    // ------------------------------------------------------------ 2. 패치 문서 대조

    public ObjectNode uploadArtifact(UUID id,long member,MultipartFile file,String role){return uploadArtifact(id,member,file,role,null);}
    /** sourceFileId: 이 패치 판이 고친 01 문서 파일. 그 종류 파일이 하나면 생략해도 된다. */
    public ObjectNode uploadArtifact(UUID id,long member,MultipartFile file,String role,UUID sourceFileId){
        owner(id,member);requireConfigured();
        if(!DOC_ROLES.contains(role))throw error(HttpStatus.BAD_REQUEST,"REGRESSION_ROLE_INVALID","매뉴얼 또는 제품설명서만 올릴 수 있습니다.");
        var files=baseFiles(id,role);
        UUID source;
        if(sourceFileId!=null){
            if(files.stream().noneMatch(document->document.fileId().equals(sourceFileId)))
                throw error(HttpStatus.BAD_REQUEST,"REGRESSION_SOURCE_INVALID","고른 파일이 01 자료의 "+label(role)+" 파일이 아닙니다.");
            source=sourceFileId;
        }else if(files.size()>1){
            throw error(HttpStatus.BAD_REQUEST,"REGRESSION_SOURCE_REQUIRED",label(role)+" 파일이 여러 개입니다. 어느 파일의 새 판인지 골라 주세요.");
        }else source=files.isEmpty()?null:files.getFirst().fileId();
        var previous=previousOf(id,role,source,Integer.MAX_VALUE);
        if(previous==null)throw error(HttpStatus.CONFLICT,"REGRESSION_BASE_REQUIRED","비교할 이전 판이 없습니다. 01 자료 등록에 최초 "+label(role)+"를 먼저 올려 주세요.");
        if(Boolean.FALSE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM regression_defects WHERE submission_id=?)",Boolean.class,id)))
            throw error(HttpStatus.CONFLICT,"REGRESSION_DEFECTS_REQUIRED","결함리포트를 먼저 올리고 결함을 저장해 주세요.");
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM regression_checks WHERE submission_id=? AND status='RUNNING')",Boolean.class,id)))
            throw error(HttpStatus.CONFLICT,"REGRESSION_CHECK_RUNNING","진행 중인 대조가 끝난 뒤 올려 주세요.");
        var upload=extract(file,MAX_DOC_CHARS);
        UUID artifact=UUID.randomUUID(),check=UUID.randomUUID();
        tx.executeWithoutResult(status->{
            int version=jdbc.queryForObject("SELECT COALESCE(max(version),1)+1 FROM regression_artifacts WHERE submission_id=? AND role=? AND source_file_id IS NOT DISTINCT FROM ?::uuid",
                Integer.class,id,role,source);
            jdbc.update("INSERT INTO regression_artifacts(artifact_id,submission_id,member_id,role,version,filename,stored_path,extracted_text,source_file_id) VALUES(?,?,?,?,?,?,?,?,?::uuid)",
                artifact,id,member,role,version,cut(upload.filename(),255),upload.storedPath().value(),upload.text(),source);
            jdbc.update("INSERT INTO regression_checks(check_id,submission_id,member_id,artifact_id,previous_label,status) VALUES(?,?,?,?,?,'RUNNING')",
                check,id,member,artifact,cut(previous.label(),300));
        });
        var body=checkBody(role,upload.filename(),previous.text(),upload.text(),defects(id));
        worker.submit(()->runCheck(check,body));
        return mapper.createObjectNode().put("artifactId",artifact.toString()).put("checkId",check.toString()).put("status","RUNNING");
    }
    /** 같은 판을 다시 대조한다(서비스 오류로 실패했을 때, 결함 대장이 바뀌었을 때). */
    public ObjectNode recheck(UUID id,long member,UUID artifact){
        owner(id,member);requireConfigured();
        var rows=jdbc.query("SELECT role,version,filename,extracted_text,source_file_id FROM regression_artifacts WHERE artifact_id=? AND submission_id=?",
            (rs,n)->new String[]{rs.getString(1),String.valueOf(rs.getInt(2)),rs.getString(3),rs.getString(4),rs.getString(5)},artifact,id);
        if(rows.isEmpty())throw new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND);
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM regression_checks WHERE submission_id=? AND status='RUNNING')",Boolean.class,id)))
            throw error(HttpStatus.CONFLICT,"REGRESSION_CHECK_RUNNING","진행 중인 대조가 끝난 뒤 다시 시도해 주세요.");
        var row=rows.getFirst();
        var previous=previousOf(id,row[0],row[4]==null?null:UUID.fromString(row[4]),Integer.parseInt(row[1]));
        UUID check=UUID.randomUUID();
        jdbc.update("INSERT INTO regression_checks(check_id,submission_id,member_id,artifact_id,previous_label,status) VALUES(?,?,?,?,?,'RUNNING')",
            check,id,member,artifact,cut(previous.label(),300));
        var body=checkBody(row[0],row[2],previous.text(),row[3],defects(id));
        worker.submit(()->runCheck(check,body));
        return mapper.createObjectNode().put("checkId",check.toString()).put("status","RUNNING");
    }
    void runCheck(UUID check,ObjectNode body){
        try{
            var answer=post("/regression/document-checks",body,1800);
            jdbc.update("UPDATE regression_checks SET status='COMPLETED',result=?::jsonb,updated_at=now() WHERE check_id=? AND status='RUNNING'",answer.toString(),check);
        }catch(RemoteFailure failure){
            jdbc.update("UPDATE regression_checks SET status='FAILED',error_code=?,updated_at=now() WHERE check_id=? AND status='RUNNING'",failure.code,check);
        }
    }
    record Previous(String label,String text){}
    private static String label(String role){return "MANUAL".equals(role)?"매뉴얼":"제품설명서";}
    /** 01 자료의 읽을 수 있는 매뉴얼·제품설명서 파일(업로드 순서). role 이 null 이면 두 종류 모두 */
    private List<com.autotest.test_management_service.domain.submission.SubmittedDocument> baseFiles(UUID id,String role){
        return persistence.findDocumentsBySubmissionId(SubmissionId.of(id)).stream()
            .filter(document->role==null?DOC_ROLES.contains(document.role().name()):document.role()==SubmissionType.valueOf(role))
            .filter(document->document.status()==SubmissionStatus.PARSED&&document.extractedText()!=null&&!document.extractedText().isBlank()).toList();
    }
    /** 다음에 올릴 판의 이전 판: 가장 최근 패치 판, 없으면 01 문서(그 종류 파일이 하나일 때). */
    Previous previous(UUID id,String role){
        var files=baseFiles(id,role);
        return previousOf(id,role,files.size()==1?files.getFirst().fileId():null,Integer.MAX_VALUE);
    }
    /**
     * 같은 01 파일(source)의 이전 판: 그보다 낮은 판 중 가장 최근 것, 없으면 그 01 파일.
     * source 가 null 이면 파일을 구분하지 않던 예전 판(그 종류의 마지막 01 파일과 비교)이다.
     */
    Previous previousOf(UUID id,String role,UUID source,int version){
        var patched=jdbc.query("SELECT version,filename,extracted_text FROM regression_artifacts WHERE submission_id=? AND role=? AND source_file_id IS NOT DISTINCT FROM ?::uuid AND version<? ORDER BY version DESC LIMIT 1",
            (rs,n)->new Previous(rs.getInt(1)+"판 "+rs.getString(2),rs.getString(3)),id,role,source,version);
        if(!patched.isEmpty())return patched.getFirst();
        Previous original=null;
        for(var document:baseFiles(id,role))
            if(source==null||document.fileId().equals(source))
                original=new Previous("1판(01 자료) "+(document.originalFilename()==null?label(role):document.originalFilename()),document.extractedText());
        return original;
    }
    ObjectNode checkBody(String role,String filename,String previousText,String newText,List<ObjectNode> defects){
        var body=mapper.createObjectNode().put("role",role).put("filename",cut(filename,255));
        body.set("oldBlocks",blocks(previousText,"MANUAL".equals(role)?"이전M-":"이전P-"));
        body.set("newBlocks",blocks(newText,"MANUAL".equals(role)?"M-":"P-"));
        var list=body.putArray("defects");
        for(var d:defects){
            var item=list.addObject();
            for(var key:List.of("defectId","target","location","title","description","expected","documentQuote","vendorStatus","vendorResponse"))item.put(key,d.path(key).asText());
        }
        return body;
    }
    ArrayNode blocks(String text,String prefix){
        var out=mapper.createArrayNode();int number=0;
        for(String block:ManualReviewService.textBlocks(text))out.addObject().put("blockId",prefix+(++number)).put("text",block);
        return out;
    }

    // ------------------------------------------------------------ 원격 호출

    static final class RemoteFailure extends Exception{final String code;RemoteFailure(String code){super(code);this.code=code;}}
    JsonNode post(String path,JsonNode body,long seconds)throws RemoteFailure{
        try{
            var response=http.send(HttpRequest.newBuilder(URI.create(endpoint+path)).header("X-Internal-Token",token).header("Content-Type","application/json")
                .timeout(Duration.ofSeconds(seconds)).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200){
                String code="";
                try{code=mapper.readTree(response.body()).path("detail").asText("");}catch(Exception ignored){}
                throw new RemoteFailure(code.matches("[A-Z][A-Z0-9_]{2,59}")?code:"REGRESSION_HTTP_"+response.statusCode());
            }
            return mapper.readTree(response.body());
        }catch(RemoteFailure failure){throw failure;}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new RemoteFailure("INTERRUPTED");}
        catch(Exception failure){
            logger.warn("regression call failed path={} type={}",path,failure.getClass().getSimpleName());
            throw new RemoteFailure(ManualReviewService.unreachable(failure)?"MANUAL_REVIEW_UNREACHABLE":"REGRESSION_CALL_FAILED");
        }
    }
}
