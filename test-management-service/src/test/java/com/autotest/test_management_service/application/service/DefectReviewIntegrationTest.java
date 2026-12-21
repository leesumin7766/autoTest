package com.autotest.test_management_service.application.service;

import com.autotest.common_lib.exception.CommonException;
import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionType;
import com.autotest.test_management_service.exception.TestManagementErrorCode;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.time.Duration;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 통합 검토(B): 검토 대상(매뉴얼·제품설명서) 시작 조건, 참고 자료 상한, 블록 번호와 지원 종료(EOL) 근거,
 * Claude 배치 한 번 제출·일시정지 뒤 이어하기, 부분 실패, 지문 변경, 입력 변경(stale), DOC_DOC 거절, 판정 필드.
 * 검토 서비스는 가짜 HTTP 서버로 대신한다(/eol/check, /defect-reviews/...).
 */
@SpringBootTest(properties={"execution.worker.enabled=false","product-description.internal-token=test-token","s3.enabled=false","s3.access-key=test","s3.secret-key=test","playwright.credentials-key-file=./build/test-playwright/credentials.key","MANUAL_REVIEW_REFERENCE_MAX_CHARS=5000"})
class DefectReviewIntegrationTest {
    static final String FINGERPRINT="fp-test";
    /** 한 문단(블록 M-1 한 개)인 사용자 매뉴얼 본문 */
    static final String MANUAL_TEXT="사용자 매뉴얼 본문입니다. 로그인 화면에서 아이디와 비밀번호를 입력합니다.";
    static final ObjectMapper mapper=new ObjectMapper();
    static final ExecutorService threads=Executors.newCachedThreadPool();
    static final HttpServer processor;
    static final AtomicInteger submits=new AtomicInteger();   // Claude 배치 제출 횟수
    static final AtomicInteger eolCalls=new AtomicInteger();  // /eol/check 호출 횟수
    static volatile boolean batchEnded=false;      // 배치 상태 조회가 ended 를 돌려주는지
    static volatile boolean resultFailure=false;   // 결과에 묶음 실패를 넣는다
    static volatile int chunkCount=1;              // 제출 응답의 묶음 수
    static volatile String resultFingerprint=FINGERPRINT;
    static volatile String lastSubmit="";          // 마지막 배치 제출 본문(맥락 확인용)
    static volatile String lastEol="";             // 마지막 지원 종료 검사 본문
    static volatile String resultChecklist="[]";   // 결과의 체크리스트 판정표
    static {
        try {
            processor=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            processor.setExecutor(threads);
            processor.createContext("/",exchange->{
                String path=exchange.getRequestURI().getPath(),method=exchange.getRequestMethod();
                byte[] request=exchange.getRequestBody().readAllBytes();
                assertEquals("test-token",exchange.getRequestHeaders().getFirst("X-Internal-Token"));
                String body="{}";
                int status=200;
                if(path.equals("/eol/check")&&"POST".equals(method)){
                    eolCalls.incrementAndGet();lastEol=new String(request,StandardCharsets.UTF_8);
                    // 검토 대상 첫 블록을 근거로 지원 종료 후보 하나를 돌려준다(블록 위치를 그대로 되돌린다)
                    var first=mapper.readTree(request).path("blocks").path(0);
                    body="{\"candidates\":[{\"type\":\"EOL_SOFTWARE\",\"role\":\""+first.path("role").asText()+"\",\"blockId\":\""+first.path("blockId").asText()
                        +"\",\"quote\":\"지원\",\"title\":\"지원 종료 소프트웨어\",\"description\":\"지원이 종료된 소프트웨어입니다\",\"reason\":\"지원 종료\"}]}";
                }
                else if(path.equals("/defect-reviews/batches")&&"POST".equals(method)){
                    submits.incrementAndGet();lastSubmit=new String(request,StandardCharsets.UTF_8);
                    var chunks=new StringBuilder();
                    for(int i=1;i<=chunkCount;i++){if(i>1)chunks.append(',');chunks.append("{\"customId\":\"b-"+i+"\",\"blocks\":[\"M-1\"]}");}
                    body="{\"batchId\":\"batch-test\",\"fingerprint\":\""+FINGERPRINT+"\",\"chunks\":["+chunks+"],\"mode\":\"mock\"}";
                }
                else if(path.endsWith("/results")){
                    String failures=resultFailure?"[{\"customId\":\"b-2\",\"blocks\":[\"M-1\"],\"code\":\"CLAUDE_REFUSED\"}]":"[]";
                    body="{\"candidates\":[{\"id\":\"c-cand-1\",\"type\":\"CLAUDE\",\"source\":\"CLAUDE\",\"criterionId\":\"D-DOC-16\",\"targets\":[\"[사용자취급설명서 M-1]\"],"
                        +"\"title\":\"오탈자 후보\",\"description\":\"설명\",\"evidence\":{\"document\":[{\"role\":\"MANUAL\",\"blockId\":\"M-1\",\"quote\":\"로그인 화면에서\"}],\"screens\":[],\"execution\":[],\"documents\":[]},"
                        +"\"typo\":null,\"coverage\":null,\"uncertainty\":null,\"status\":\"NEEDS_REVIEW\"}],\"unverified\":[],\"failures\":"+failures+","
                        +"\"usage\":{\"input\":1,\"cacheRead\":0,\"cacheWrite\":0,\"output\":1},\"checklist\":"+resultChecklist+",\"model\":\"claude-test\",\"fingerprint\":\""+resultFingerprint+"\"}";
                }
                else if(path.startsWith("/defect-reviews/batches/")) body="{\"status\":\""+(batchEnded?"ended":"in_progress")+"\",\"counts\":{}}";
                else if(path.endsWith("/close")) body="{\"stopped\":true}";
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                try{exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);}
                catch(java.io.IOException ignored){}finally{exchange.close();}
            });
            processor.start();
        } catch(Exception e){throw new ExceptionInInitializerError(e);}
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry){
        registry.add("MANUAL_REVIEW_SERVICE_URL",()->"http://localhost:"+processor.getAddress().getPort());
        registry.add("spring.datasource.url",()->{
            String url=System.getenv().getOrDefault("AUTOTEST_TEST_DATABASE_URL","jdbc:postgresql://localhost:5432/autotest_test");
            if(!URI.create(url.substring(5)).getPath().endsWith("_test"))throw new IllegalStateException("An isolated *_test database is required");return url;
        });
    }
    @AfterAll static void close(){processor.stop(0);threads.shutdownNow();}
    @Autowired JdbcTemplate jdbc;
    @Autowired ManualReviewService service;
    @Autowired SubmissionPersistenceService persistence;
    @MockBean FileStoragePort storage;

    /** 제출 하나를 만들고 검토 서비스 가짜 상태를 처음으로 되돌린다. 문서는 document()로 넣는다 */
    private UUID submission(long member){
        var submission=UUID.randomUUID();
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES(?,?,1,'PARSED',now())",submission,member);
        submits.set(0);eolCalls.set(0);batchEnded=false;resultFailure=false;chunkCount=1;resultFingerprint=FINGERPRINT;resultChecklist="[]";
        return submission;
    }
    /** 읽을 수 있는 문서(PARSED, 글자 있음) 한 건. 형식은 파일 형식 표시만 바꾼다(검토는 글자로 한다) */
    private void document(UUID submission,SubmissionType role,String format,String filename,String text){
        jdbc.update("INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,mime_type,stored_path,extracted_text,status,uploaded_at) VALUES(?,?,?,?,?,?,'application/octet-stream','local:fixture',?,'PARSED',now())",
            UUID.randomUUID(),submission,role.name(),fileType(format),format,filename,text);
    }
    /** file_type 열은 큰 분류(PDF·WORD·EXCEL·HWP)다 */
    private static String fileType(String format){
        return switch(format){case "DOC","DOCX"->"WORD";case "XLS","XLSX"->"EXCEL";case "HWP","HWPX"->"HWP";default->format;};
    }
    /** 사용자 매뉴얼 한 건(DOCX)이 있는 제출 */
    private UUID withManual(long member){
        var submission=submission(member);
        document(submission,SubmissionType.MANUAL,"DOCX","manual.docx",MANUAL_TEXT);
        return submission;
    }
    private JsonNode job(UUID submission,long member,UUID job){return service.get(submission,member,job).path("job");}
    private void await(BooleanSupplier condition)throws InterruptedException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(!condition.getAsBoolean()&&System.nanoTime()<deadline)Thread.sleep(30);
        assertTrue(condition.getAsBoolean(),"condition not reached in time");
    }
    private JsonNode awaitDone(UUID submission,long member,UUID job)throws InterruptedException{
        await(()->!"RUNNING".equals(job(submission,member,job).path("status").asText())&&!"PAUSING".equals(job(submission,member,job).path("status").asText()));
        return job(submission,member,job);
    }
    private void cleanup(UUID submission){
        jdbc.update("DELETE FROM manual_review_pages WHERE job_id IN (SELECT job_id FROM manual_review_jobs WHERE submission_id=?)",submission);
        jdbc.update("DELETE FROM manual_review_jobs WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM functional_menu_jobs WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM submission_ai_deliveries WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM playwright_crawl_pages WHERE job_id IN (SELECT job_id FROM playwright_crawl_jobs WHERE submission_id=?)",submission);
        jdbc.update("DELETE FROM playwright_crawl_jobs WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM submission_files WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM submissions WHERE submission_id=?",submission);
    }

    /** 사용자 매뉴얼(DOCX)만으로 Claude 검사(TYPO)가 요약 없이 끝까지 간다. 맥락에는 summary 가 없다 */
    @Test void nonPdfManualCompletesWithoutAnySummary()throws Exception{
        var submission=withManual(98501);UUID job=null;
        try{
            batchEnded=true;
            job=UUID.fromString(service.start(submission,98501,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98501,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(1,submits.get());
            assertEquals("manual.docx",done.path("filename").asText());
            var request=mapper.readTree(lastSubmit);
            var target=request.path("targets").get(0);
            assertEquals("MANUAL",target.path("role").asText());
            assertEquals("M-1",target.path("blocks").get(0).path("blockId").asText());
            assertEquals(MANUAL_TEXT,target.path("blocks").get(0).path("text").asText());
            assertEquals("MANUAL",request.path("references").get(0).path("role").asText());
            assertFalse(request.path("context").has("summary"));
            assertEquals("manual.docx",done.path("output").path("options").path("targets").get(0).path("filename").asText());
        }finally{batchEnded=false;cleanup(submission);}
    }

    /** 제품설명서만 있어도 시작한다. 지원 종료 검사 본문에는 P-n 블록이 들어가고, Claude 는 부르지 않는다 */
    @Test void productDescriptionAloneCanStart()throws Exception{
        var submission=submission(98502);UUID job=null;
        try{
            document(submission,SubmissionType.PRODUCT_DESCRIPTION,"XLSX","product.xlsx","제품 설명 본문입니다. 제품의 주요 기능을 설명합니다.");
            job=UUID.fromString(service.start(submission,98502,List.of("EOL"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98502,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(1,eolCalls.get());
            assertEquals(0,submits.get());
            var block=mapper.readTree(lastEol).path("blocks").get(0);
            assertEquals("PRODUCT_DESCRIPTION",block.path("role").asText());
            assertEquals("P-1",block.path("blockId").asText());
            assertEquals("PRODUCT_DESCRIPTION",done.path("output").path("options").path("targets").get(0).path("role").asText());
        }finally{cleanup(submission);}
    }

    /** 지원 종료 후보는 검토 대상 블록 위치(blockId)와 대상 표기를 가진다 */
    @Test void eolCandidateCarriesItsBlockLocation()throws Exception{
        var submission=withManual(98503);UUID job=null;
        try{
            job=UUID.fromString(service.start(submission,98503,List.of("EOL"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98503,job);
            var candidate=done.path("output").path("candidates").get(0);
            assertEquals("EOL_SOFTWARE",candidate.path("type").asText());
            assertEquals("D-DOC-19",candidate.path("criterionId").asText());
            assertEquals("MANUAL",candidate.path("evidence").path("document").get(0).path("role").asText());
            assertEquals("M-1",candidate.path("evidence").path("document").get(0).path("blockId").asText());
            // 대상 표기와 근거에 블록이 든 파일 이름이 붙는다(쪽 위치가 저장되지 않은 파일은 쪽 없이)
            String file=candidate.path("evidence").path("document").get(0).path("filename").asText();
            assertFalse(file.isBlank());
            assertEquals("[사용자취급설명서 M-1 · "+file+"]",candidate.path("targets").get(0).asText());
            assertTrue(candidate.path("page").isNull());
        }finally{cleanup(submission);}
    }

    /** 검토 대상이 없으면(참고 자료만 있으면) 시작이 막힌다 */
    @Test void targetIsRequired()throws Exception{
        var submission=submission(98504);
        try{
            document(submission,SubmissionType.FUNCTION_LIST,"DOCX","list.docx","기능 목록 본문입니다. 로그인 기능이 있습니다.");
            var error=assertThrows(CommonException.class,()->service.start(submission,98504,List.of("TYPO"),null,null));
            assertEquals(TestManagementErrorCode.MANUAL_REVIEW_TARGET_REQUIRED,error.getErrorCode());
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM manual_review_jobs WHERE submission_id=?",Integer.class,submission));
        }finally{cleanup(submission);}
    }

    /** 참고 자료 글자 합계가 상한(테스트에서 5000자)을 넘으면 자르지 않고 거절한다 */
    @Test void referenceTextOverTheLimitIsRefused()throws Exception{
        var submission=withManual(98505);
        try{
            document(submission,SubmissionType.FUNCTION_LIST,"DOCX","list.docx","기능 ".repeat(3000));
            var error=assertThrows(CommonException.class,()->service.start(submission,98505,List.of("TYPO"),null,null));
            assertEquals(TestManagementErrorCode.MANUAL_REVIEW_REFERENCE_TOO_LARGE,error.getErrorCode());
        }finally{cleanup(submission);}
    }

    /** 검토 대상 글자가 바뀌면 작업은 오래됨(stale)이고, 이어하기는 MANUAL_REVIEW_INPUT_CHANGED 로 막힌다 */
    @Test void changedManualTextMakesTheJobStaleAndBlocksResume()throws Exception{
        var submission=withManual(98506);UUID job=null;
        try{
            job=UUID.fromString(service.start(submission,98506,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            final UUID started=job;
            await(()->"CLAUDE_WAITING".equals(job(submission,98506,started).path("progress").path("stage").asText()));
            service.pause(submission,98506,started);
            await(()->"PAUSED".equals(job(submission,98506,started).path("status").asText()));
            assertFalse(job(submission,98506,started).path("stale").asBoolean());
            jdbc.update("UPDATE submission_files SET extracted_text=? WHERE submission_id=? AND role='MANUAL'","바뀐 매뉴얼 본문입니다. 설치 화면이 추가되었습니다.",submission);
            assertTrue(job(submission,98506,started).path("stale").asBoolean());
            assertFalse(job(submission,98506,started).path("resumable").asBoolean());
            var error=assertThrows(CommonException.class,()->service.resume(submission,98506,started));
            assertEquals(TestManagementErrorCode.MANUAL_REVIEW_INPUT_CHANGED,error.getErrorCode());
        }finally{batchEnded=false;cleanup(submission);}
    }

    @Test void menuAndExecutionChecksNeedApprovedInputs()throws Exception{
        var submission=withManual(98507);
        try{
            var crawl=assertThrows(CommonException.class,()->service.start(submission,98507,List.of("DOC_MENU"),null,null));
            assertEquals(TestManagementErrorCode.DEFECT_REVIEW_CRAWL_REQUIRED,crawl.getErrorCode());
            var execution=assertThrows(CommonException.class,()->service.start(submission,98507,List.of("DOC_EXECUTION"),null,null));
            assertEquals(TestManagementErrorCode.EXECUTION_NOT_AVAILABLE,execution.getErrorCode());
            var unknown=assertThrows(CommonException.class,()->service.start(submission,98507,List.of("NOPE"),null,null));
            assertEquals(TestManagementErrorCode.MANUAL_REVIEW_CHECKS_INVALID,unknown.getErrorCode());
        }finally{cleanup(submission);}
    }

    /** DOC_DOC(문서 간 차이)은 더 이상 없다. 요청하면 검사 항목 오류이고 작업을 만들지 않는다 */
    @Test void docDocIsRejected()throws Exception{
        var submission=withManual(98508);
        try{
            var rejected=assertThrows(CommonException.class,()->service.start(submission,98508,List.of("DOC_DOC"),null,null));
            assertEquals(TestManagementErrorCode.MANUAL_REVIEW_CHECKS_INVALID,rejected.getErrorCode());
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM manual_review_jobs WHERE submission_id=?",Integer.class,submission));
        }finally{batchEnded=false;cleanup(submission);}
    }

    @Test void claudeBatchIsSubmittedOnceAndResumesAfterPause()throws Exception{
        var submission=withManual(98509);UUID job=null;
        try{
            job=UUID.fromString(service.start(submission,98509,List.of("TYPO","EOL"),null,null).path("job").path("jobId").asText());
            final UUID started=job;
            await(()->"CLAUDE_WAITING".equals(job(submission,98509,started).path("progress").path("stage").asText()));
            assertEquals(1,submits.get());
            var request=mapper.readTree(lastSubmit);
            assertFalse(request.path("context").has("summary"),"no summary in the Claude context");
            assertTrue(request.path("context").path("screens").isNull());
            assertTrue(request.path("context").path("previousDecisions").isArray());
            service.pause(submission,98509,started);
            await(()->"PAUSED".equals(job(submission,98509,started).path("status").asText()));
            batchEnded=true;
            service.resume(submission,98509,started);
            var done=awaitDone(submission,98509,started);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(1,submits.get(),"the batch id is saved, so resume must not submit again");
            assertEquals("batch-test",done.path("output").path("claude").path("batchId").asText());
            JsonNode claude=null;
            for(var candidate:done.path("output").path("candidates"))if("CLAUDE".equals(candidate.path("type").asText()))claude=candidate;
            assertNotNull(claude);
            assertEquals("로그인 화면에서",claude.path("quote").asText());
            assertEquals("MANUAL",claude.path("evidence").path("document").get(0).path("role").asText());
            assertEquals("M-1",claude.path("evidence").path("document").get(0).path("blockId").asText());
            assertEquals(claude.path("description").asText(),claude.path("reason").asText());
            // 판정: 대상·품질 특성·심각도를 저장하고, 기각하면 세 값을 비운다
            String id=claude.path("id").asText();
            var decided=service.decide(submission,98509,started,id,"CONFIRMED",null,List.of("[사용자취급설명서 M-1]"),"SECURITY","H");
            assertEquals("H",decided.path("job").path("decisions").path(id).path("severity").asText());
            assertEquals("SECURITY",decided.path("job").path("decisions").path(id).path("qualityCharacteristic").asText());
            var dismissed=service.decide(submission,98509,started,id,"DISMISSED",null,List.of("x"),"SECURITY","H");
            assertTrue(dismissed.path("job").path("decisions").path(id).path("severity").isNull());
            assertTrue(dismissed.path("job").path("decisions").path(id).path("targets").isNull());
        }finally{batchEnded=false;cleanup(submission);}
    }

    /** 문서 체크리스트: 04 TC 템플릿 항목을 보내고, 판정표를 저장한다. 검토 대상이 없는 제품설명서 항목은 '문서 없음'이다 */
    @Test void checklistIsSentFromTheTcTemplateAndTheVerdictTableIsSaved()throws Exception{
        var submission=withManual(98511);UUID job=null;
        try{
            batchEnded=true;
            resultChecklist="[{\"id\":\"USER_MANUAL-05\",\"role\":\"MANUAL\",\"item\":\"공급자 정보\",\"defectSummary\":\"제품 공급자 정보 미제공\",\"severity\":\"M\",\"verdict\":\"NOT_PROVIDED\",\"evidence\":[],\"reason\":\"\",\"coverage\":\"전체\",\"note\":\"\"}]";
            assertTrue(ManualReviewService.DEFAULT_CHECKS.contains("CHECKLIST"),"checklist review runs by default");
            job=UUID.fromString(service.start(submission,98511,List.of("CHECKLIST"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98511,job);
            assertEquals("COMPLETED",done.path("status").asText());
            var sent=mapper.readTree(lastSubmit).path("checklist");
            assertEquals(29,sent.size());
            int manual=0;for(var item:sent)if("MANUAL".equals(item.path("role").asText()))manual++;
            assertEquals(22,manual);
            var supplier=sent.get(4);
            assertEquals("PRODUCT_DESCRIPTION",supplier.path("role").asText());
            assertFalse(supplier.path("defectSummary").asText().contains("\n"));
            assertTrue(Set.of("H","M","L").contains(supplier.path("severity").asText()));
            var table=done.path("output").path("checklist");
            assertEquals(1+7,table.size());
            assertEquals("NOT_PROVIDED",table.get(0).path("verdict").asText());
            assertEquals("TARGET_MISSING",table.get(1).path("verdict").asText());
            assertEquals("PRODUCT_DESCRIPTION",table.get(1).path("role").asText());
        }finally{batchEnded=false;cleanup(submission);}
    }

    @Test void partialBatchFailureMarksJobPartial()throws Exception{
        var submission=withManual(98510);UUID job=null;
        try{
            chunkCount=2;resultFailure=true;batchEnded=true;
            job=UUID.fromString(service.start(submission,98510,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98510,job);
            assertEquals("PARTIAL",done.path("status").asText());
            assertEquals("CLAUDE_REFUSED",done.path("output").path("claude").path("failures").get(0).path("code").asText());
            // 성공한 묶음의 후보는 남는다
            assertEquals(1,done.path("output").path("candidates").size());
        }finally{batchEnded=false;cleanup(submission);}
    }

    @Test void changedFingerprintFailsTheJob()throws Exception{
        var submission=withManual(98511);UUID job=null;
        try{
            resultFingerprint="fp-other";batchEnded=true;
            job=UUID.fromString(service.start(submission,98511,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98511,job);
            assertEquals("FAILED",done.path("status").asText());
            assertEquals("FINGERPRINT_CHANGED",done.path("errorCode").asText());
            assertFalse(done.path("resumable").asBoolean());
        }finally{resultFingerprint=FINGERPRINT;batchEnded=false;cleanup(submission);}
    }

    /** 02 수집 작업(완료, 수집 페이지 1건)을 넣고 작업 id 를 돌려준다 */
    private UUID crawl(UUID submission,long member)throws Exception{
        var crawl=UUID.randomUUID();
        jdbc.update("INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,status,setup_snapshot,document_digest,execution_mode,purpose,page_count) VALUES(?,?,?,'COMPLETED','{\"targetUrl\":\"https://example.test\"}'::jsonb,'test','LOCAL','CRAWL',1)",
            crawl,submission,member);
        jdbc.update("INSERT INTO playwright_crawl_pages(job_id,page_index,url,title,body_text,elements,links,screenshot) VALUES(?,0,'https://example.test/login','로그인 화면','아이디 비밀번호 로그인','[]'::jsonb,'[]'::jsonb,?)",
            crawl,new byte[]{1});
        return crawl;
    }
    /** 같은 수집을 쓰는 승인 메뉴(행 1건). 문서 지문은 현재 문서와 같다 */
    private UUID approvedMenu(UUID submission,long member,UUID crawl)throws Exception{
        var menu=UUID.randomUUID();
        var digest=DocumentDigest.of(persistence.deliveryDocuments(persistence.findDocumentsBySubmissionId(SubmissionId.of(submission))));
        jdbc.update("INSERT INTO functional_menu_jobs(job_id,submission_id,member_id,crawl_job_id,document_digest,product_name,rules_version,status,generation_mode,revision,snapshot,output) VALUES(?,?,?,?,?,'검증용 제품','functional-v1','APPROVED','REAL',1,'{\"warnings\":[],\"evidence\":[]}'::jsonb,?::jsonb)",
            menu,submission,member,crawl,digest,"{\"rows\":[{\"rowId\":\"r1\",\"functionName\":\"로그인\",\"location\":\"설정\",\"matchedMenuKeys\":[]}]}");
        return menu;
    }
    /** 03 메뉴 없이 02 수집만 있으면 DOC_MENU 가 시작되고, 맥락 screens 는 수집 페이지만 가진다(메뉴 위치 없음) */
    @Test void documentToScreenWorksFromTheCrawlAlone()throws Exception{
        var submission=withManual(98512);UUID job=null;
        try{
            var crawl=crawl(submission,98512);batchEnded=true;
            job=UUID.fromString(service.start(submission,98512,List.of("DOC_MENU"),null,null).path("job").path("jobId").asText());
            assertEquals("COMPLETED",awaitDone(submission,98512,job).path("status").asText());
            assertEquals(crawl.toString(),jdbc.queryForObject("SELECT options->>'crawlJobId' FROM manual_review_jobs WHERE job_id=?",String.class,job));
            assertNull(jdbc.queryForObject("SELECT options->>'menuJobId' FROM manual_review_jobs WHERE job_id=?",String.class,job));
            var screens=mapper.readTree(lastSubmit).path("context").path("screens");
            assertEquals(crawl.toString(),screens.path("crawlJobId").asText());
            assertTrue(screens.path("menuJobId").isNull());
            assertEquals(0,screens.path("nodes").size());
            assertEquals(0,screens.path("rows").size());
            assertEquals("page:0",screens.path("pages").get(0).path("id").asText());
            assertEquals("로그인 화면",screens.path("pages").get(0).path("title").asText());
        }finally{batchEnded=false;cleanup(submission);}
    }

    /** 승인 메뉴는 같은 수집일 때만 붙는다. 수집이 바뀌었으면 조용히 빠지고, 고른 메뉴가 안 맞으면 막는다 */
    @Test void menuIsAttachedOnlyWhenItUsesTheSelectedCrawl()throws Exception{
        var submission=withManual(98513);
        try{
            // 메뉴 상태 조회는 문서 세트의 사전 검증 기록도 확인한다. 기능리스트와 DELIVERED 검증을 갖춘다
            jdbc.update("INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,mime_type,stored_path,extracted_text,status,uploaded_at) VALUES(?,?,'FUNCTION_LIST','PDF','PDF','list.pdf','application/pdf','local:list','function list text','PARSED',now())",UUID.randomUUID(),submission);
            jdbc.update("INSERT INTO submission_ai_deliveries(submission_id,status,attempt_count,preflight_result,verified_document_digest,updated_at) VALUES(?,'DELIVERED',1,'{\"decision\":\"READY\",\"warnings\":[]}'::jsonb,?,now())",
                submission,DocumentDigest.of(persistence.deliveryDocuments(persistence.findDocumentsBySubmissionId(SubmissionId.of(submission)))));
            batchEnded=true;
            var first=crawl(submission,98513);var menu=approvedMenu(submission,98513,first);
            UUID job=UUID.fromString(service.start(submission,98513,List.of("DOC_MENU"),null,null).path("job").path("jobId").asText());
            assertEquals("COMPLETED",awaitDone(submission,98513,job).path("status").asText());
            assertEquals(menu.toString(),jdbc.queryForObject("SELECT options->>'menuJobId' FROM manual_review_jobs WHERE job_id=?",String.class,job));
            assertEquals(menu.toString(),mapper.readTree(lastSubmit).path("context").path("screens").path("menuJobId").asText());

            // 더 최근의 수집이 생기면 최신 수집을 쓰고, 이 메뉴는 다른 수집의 것이므로 조용히 뺀다
            var second=crawl(submission,98513);
            UUID later=UUID.fromString(service.start(submission,98513,List.of("DOC_MENU"),null,null).path("job").path("jobId").asText());
            assertEquals("COMPLETED",awaitDone(submission,98513,later).path("status").asText());
            assertEquals(second.toString(),jdbc.queryForObject("SELECT options->>'crawlJobId' FROM manual_review_jobs WHERE job_id=?",String.class,later));
            assertNull(jdbc.queryForObject("SELECT options->>'menuJobId' FROM manual_review_jobs WHERE job_id=?",String.class,later));
            assertTrue(mapper.readTree(lastSubmit).path("context").path("screens").path("menuJobId").isNull());

            // 메뉴를 직접 골랐는데 수집이 다르면 명시 선택은 존중해 막는다
            var explicit=assertThrows(CommonException.class,()->service.start(submission,98513,List.of("DOC_MENU"),menu,null));
            assertEquals(TestManagementErrorCode.DEFECT_REVIEW_MENU_NOT_APPROVED,explicit.getErrorCode());
        }finally{batchEnded=false;cleanup(submission);}
    }

    /** 같은 후보 키: 페이지 번호·공백 차이·NFC/NFD 차이는 무시하고, 기준이나 문구가 다르면 다른 키다 */
    @Test void matchKeyIgnoresPageWhitespaceAndCompositionButNotText()throws Exception{
        var first=mapper.readTree("{\"criterionId\":\"D-DOC-16\",\"title\":\"t\",\"evidence\":{\"document\":[{\"page\":3,\"blockId\":\"3:1\",\"quote\":\"사용   설명서\\n\"}]}}");
        String decomposed=java.text.Normalizer.normalize("사용 설명서",java.text.Normalizer.Form.NFD);
        var moved=mapper.createObjectNode().put("criterionId","D-DOC-16").put("title","다른 제목");
        moved.putObject("evidence").putArray("document").addObject().put("page",9).put("blockId","9:4").put("quote"," "+decomposed+" ");
        assertEquals(ManualReviewService.matchKey(first),ManualReviewService.matchKey(moved));
        var otherCriterion=moved.deepCopy().put("criterionId","D-DOC-01");
        assertNotEquals(ManualReviewService.matchKey(first),ManualReviewService.matchKey(otherCriterion));
        var otherText=mapper.readTree("{\"criterionId\":\"D-DOC-16\",\"title\":\"t\",\"evidence\":{\"document\":[{\"page\":3,\"blockId\":\"3:1\",\"quote\":\"설명서 사용\"}]}}");
        assertNotEquals(ManualReviewService.matchKey(first),ManualReviewService.matchKey(otherText));
        // 문서 근거가 없으면 제목이 대표 문구다
        var summaryA=mapper.readTree("{\"criterionId\":\"REQUEST\",\"title\":\"서버 주소\"}");
        var summaryB=mapper.readTree("{\"criterionId\":\"REQUEST\",\"title\":\" 서버  주소 \"}");
        assertEquals(ManualReviewService.matchKey(summaryA),ManualReviewService.matchKey(summaryB));
        assertEquals(24,ManualReviewService.matchKey(summaryA).length());
    }

    /**
     * 이전 판정: 같은 제출의 이전 작업 판정이 새 후보에 붙고 맥락에 들어간다. 다른 제출의 판정(더 최근)은 섞이지 않는다.
     * 제출 뒤에 이전 판정을 바꿔도 이어하기는 제출 때의 맥락으로 계속하고(CONTEXT_CHANGED 없음), 결과의 이전 판정은 그때 기준이다.
     */
    @Test void previousDecisionsAttachWithinOneSubmissionOnly()throws Exception{
        var submission=withManual(98514);
        var other=withManual(98515);UUID first=null,third=null;
        try{
            batchEnded=true;
            first=runTypo(submission,98514);
            service.decide(submission,98514,first,"c-cand-1","DISMISSED",null);
            var otherJob=runTypo(other,98515);
            service.decide(other,98515,otherJob,"c-cand-1","CONFIRMED",null,List.of("다른 제출"),"SECURITY","H");

            var second=runTypo(submission,98514);
            var candidate=job(submission,98514,second).path("output").path("candidates").get(0);
            assertEquals(24,candidate.path("matchKey").asText().length());
            assertEquals("DISMISSED",candidate.path("previousDecision").path("decision").asText());
            assertEquals(first.toString(),candidate.path("previousDecision").path("jobId").asText());
            assertFalse(candidate.path("previousDecision").path("decidedAt").isMissingNode());
            var context=mapper.readTree(lastSubmit).path("context").path("previousDecisions");
            assertEquals(1,context.size(),"only the same submission's decisions are in the context");
            assertEquals("DISMISSED",context.get(0).path("decision").asText());
            assertEquals("D-DOC-16",context.get(0).path("criterionId").asText());
            assertEquals("로그인 화면에서",context.get(0).path("quote").asText());

            // 판정을 바꾼 뒤 이어하기: 제출 때 맥락으로 계속하고, 결과의 이전 판정은 바뀐 뒤 기준이다
            batchEnded=false;
            third=UUID.fromString(service.start(submission,98514,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            final UUID started=third;
            await(()->"CLAUDE_WAITING".equals(job(submission,98514,started).path("progress").path("stage").asText()));
            int before=submits.get();
            service.pause(submission,98514,third);
            await(()->"PAUSED".equals(job(submission,98514,started).path("status").asText()));
            service.decide(submission,98514,first,"c-cand-1","CONFIRMED",null,null,"USABILITY","M");
            batchEnded=true;
            service.resume(submission,98514,third);
            var done=awaitDone(submission,98514,third);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(before,submits.get(),"resume must not submit again or fail on the changed decision");
            assertEquals("CONFIRMED",done.path("output").path("candidates").get(0).path("previousDecision").path("decision").asText());
            assertFalse(done.path("output").path("options").has("previousDecisions"));
        }finally{batchEnded=false;cleanup(submission);cleanup(other);}
    }

    /** 맥락 테스트용: TYPO 만 검사하는 작업을 끝까지 돌리고 작업 id 를 돌려준다 */
    private UUID runTypo(UUID submission,long member)throws Exception{
        var job=UUID.fromString(service.start(submission,member,List.of("TYPO"),null,null).path("job").path("jobId").asText());
        assertEquals("COMPLETED",awaitDone(submission,member,job).path("status").asText());
        return job;
    }
}
