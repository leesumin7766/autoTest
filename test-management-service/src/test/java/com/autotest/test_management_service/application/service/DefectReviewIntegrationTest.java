package com.autotest.test_management_service.application.service;

import com.autotest.common_lib.exception.CommonException;
import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.exception.TestManagementErrorCode;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** 통합 검토(5B): 시작 조건, typo=false, Claude 배치 한 번 제출·일시정지 뒤 이어하기, 부분 실패, 지문 변경, DOC_DOC 만의 요약 후보, 판정 필드 */
@SpringBootTest(properties={"execution.worker.enabled=false","product-description.internal-token=test-token","s3.enabled=false","s3.access-key=test","s3.secret-key=test","playwright.credentials-key-file=./build/test-playwright/credentials.key"})
class DefectReviewIntegrationTest {
    static final String EXTRACTOR="d".repeat(64);
    static final String FINGERPRINT="fp-test";
    static final ObjectMapper mapper=new ObjectMapper();
    static final ExecutorService threads=Executors.newCachedThreadPool();
    static final HttpServer processor;
    static final List<String> pageBodies=new CopyOnWriteArrayList<>();
    static final AtomicInteger submits=new AtomicInteger();
    static volatile boolean batchEnded=false;      // 배치 상태 조회가 ended 를 돌려주는지
    static volatile boolean resultFailure=false;   // 결과에 묶음 실패를 넣는다
    static volatile int chunkCount=1;              // 제출 응답의 묶음 수
    static volatile String resultFingerprint=FINGERPRINT;
    static volatile String lastSubmit="";          // 마지막 배치 제출 본문(맥락 확인용)
    static {
        try {
            processor=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            processor.setExecutor(threads);
            processor.createContext("/",exchange->{
                String path=exchange.getRequestURI().getPath(),method=exchange.getRequestMethod();
                byte[] request=exchange.getRequestBody().readAllBytes();
                assertEquals("test-token",exchange.getRequestHeaders().getFirst("X-Internal-Token"));
                String body="{}";
                if(path.endsWith("/summaries/fingerprint")) body="{\"fingerprint\":\""+FINGERPRINT+"\"}";
                else if(path.endsWith("/prepare")) body="{\"totalPages\":2,\"processorVersion\":\"fixture-v2\",\"extractorVersion\":\""+EXTRACTOR+"\"}";
                else if(path.endsWith("/close")) body="{\"stopped\":true}";
                else if(path.equals("/defect-reviews/batches")&&"POST".equals(method)){
                    submits.incrementAndGet();lastSubmit=new String(request,StandardCharsets.UTF_8);
                    var chunks=new StringBuilder();
                    for(int i=1;i<=chunkCount;i++){if(i>1)chunks.append(',');chunks.append("{\"customId\":\"p1-2-"+i+"\",\"pages\":[1,2]}");}
                    body="{\"batchId\":\"batch-test\",\"fingerprint\":\""+FINGERPRINT+"\",\"chunks\":["+chunks+"],\"mode\":\"mock\"}";
                }
                else if(path.endsWith("/results")){
                    String failures=resultFailure?"[{\"customId\":\"p1-2-2\",\"pages\":[1,2],\"code\":\"CLAUDE_REFUSED\"}]":"[]";
                    body="{\"candidates\":[{\"id\":\"c-cand-1\",\"type\":\"CLAUDE\",\"source\":\"CLAUDE\",\"criterionId\":\"D-DOC-16\",\"targets\":[\"[fixture.pdf p.1]\"],"
                        +"\"title\":\"오탈자 후보\",\"description\":\"설명\",\"evidence\":{\"document\":[{\"page\":1,\"blockId\":\"1:0\",\"bbox\":null,\"quote\":\"page 1 text\"}],\"screens\":[],\"execution\":[],\"documents\":[]},"
                        +"\"typo\":null,\"coverage\":null,\"uncertainty\":null,\"status\":\"NEEDS_REVIEW\"}],\"unverified\":[],\"failures\":"+failures+","
                        +"\"usage\":{\"input\":1,\"cacheRead\":0,\"cacheWrite\":0,\"output\":1},\"model\":\"claude-test\",\"fingerprint\":\""+resultFingerprint+"\"}";
                }
                else if(path.startsWith("/defect-reviews/batches/")) body="{\"status\":\""+(batchEnded?"ended":"in_progress")+"\",\"counts\":{}}";
                else if(path.contains("/pages/")){
                    String[] parts=path.split("/");int page=Integer.parseInt(parts[5]);boolean review=path.endsWith("/review");
                    pageBodies.add(new String(request,StandardCharsets.UTF_8));
                    String extraction="{\"blocks\":[{\"page\":"+page+",\"blockId\":\""+page+":0\",\"text\":\"page "+page+" text\",\"bbox\":null,\"source\":\"PDF_TEXT\"}],"
                        +"\"pageCount\":2,\"emptyPages\":[],\"nativePages\":["+page+"],\"ocrPages\":[],\"imagePages\":[]}";
                    if(review)extraction=mapper.readTree(request).path("extraction").toString();
                    body="{\"status\":\"COMPLETED\",\"page\":"+page+",\"pageCount\":2,\"failedChunks\":0,\"reviewedChunks\":1,\"retriedChunks\":0,"
                        +"\"blockCount\":1,\"nativePageCount\":1,\"ocrPageCount\":0,\"emptyPages\":[],\"extractedCharacterCount\":10,"
                        +"\"catalogVersion\":\"fixture-v1\",\"catalogProducts\":[],\"warnings\":[],\"candidates\":[],\"extraction\":"+extraction+"}";
                }
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                try{exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}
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

    static String sha(String text){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    private UUID submission(long member,String fixture){
        var submission=UUID.randomUUID();var file=UUID.randomUUID();
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES(?,?,1,'PARSED',now())",submission,member);
        jdbc.update("INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,mime_type,stored_path,extracted_text,status,uploaded_at) VALUES(?,?,'MANUAL','PDF','PDF','fixture.pdf','application/pdf','local:fixture','fixture source','PARSED',now())",file,submission);
        when(storage.load(any())).thenAnswer(call->new ByteArrayInputStream(fixture.getBytes(StandardCharsets.US_ASCII)));
        pageBodies.clear();submits.set(0);batchEnded=false;resultFailure=false;chunkCount=1;resultFingerprint=FINGERPRINT;
        return submission;
    }
    /** 요약 행을 직접 넣는다. 지문은 검토 서비스 지문으로 계산한 입력 지문이라 fingerprint 를 바꾸면 stale 이 된다 */
    private void summary(UUID submission,long member,String fingerprint){
        jdbc.update("INSERT INTO test_set_summaries(summary_id,submission_id,member_id,input_digest,status,output,fingerprint,finished_at) VALUES(?,?,?,?,'COMPLETED',?::jsonb,?,now())",
            UUID.randomUUID(),submission,member,TestSetSummaryService.digest(persistence.findDocumentsBySubmissionId(SubmissionId.of(submission)),fingerprint),
            "{\"product\":null,\"documents\":[],\"environment\":[],\"features\":[],\"terminology\":[],\"scope\":{\"included\":[],\"excluded\":[]},"
            +"\"crossDocumentDifferences\":[{\"topic\":\"버전\",\"statements\":[{\"role\":\"MANUAL\",\"quote\":\"v1\"},{\"role\":\"FUNCTION_LIST\",\"quote\":\"v2\"}],\"note\":\"버전 표기 불일치\"}],"
            +"\"requests\":[{\"item\":\"서버 주소\",\"reason\":\"자료에 없음\"}],\"uncertainties\":[]}",
            fingerprint);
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
    private void cleanup(UUID submission,String digest){
        jdbc.update("DELETE FROM manual_review_pages WHERE job_id IN (SELECT job_id FROM manual_review_jobs WHERE submission_id=?)",submission);
        jdbc.update("DELETE FROM manual_review_jobs WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM test_set_summaries WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM document_page_extractions WHERE sha256=?",digest);
        jdbc.update("DELETE FROM submission_files WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM submissions WHERE submission_id=?",submission);
    }
    @Test void startNeedsAFreshSummary()throws Exception{
        var digest=sha("%PDF-defect-summary");var submission=submission(98501,"%PDF-defect-summary");
        try{
            var missing=assertThrows(CommonException.class,()->service.start(submission,98501,List.of("TYPO"),null,null));
            assertEquals(TestManagementErrorCode.TEST_SET_SUMMARY_REQUIRED,missing.getErrorCode());
            summary(submission,98501,"fp-old");
            var stale=assertThrows(CommonException.class,()->service.start(submission,98501,List.of("TYPO"),null,null));
            assertEquals(TestManagementErrorCode.TEST_SET_SUMMARY_REQUIRED,stale.getErrorCode());
        }finally{cleanup(submission,digest);}
    }

    @Test void menuAndExecutionChecksNeedApprovedInputs()throws Exception{
        var digest=sha("%PDF-defect-inputs");var submission=submission(98502,"%PDF-defect-inputs");
        try{
            summary(submission,98502,FINGERPRINT);
            var menu=assertThrows(CommonException.class,()->service.start(submission,98502,List.of("DOC_MENU"),null,null));
            assertEquals(TestManagementErrorCode.DEFECT_REVIEW_MENU_NOT_APPROVED,menu.getErrorCode());
            var execution=assertThrows(CommonException.class,()->service.start(submission,98502,List.of("DOC_EXECUTION"),null,null));
            assertEquals(TestManagementErrorCode.EXECUTION_NOT_AVAILABLE,execution.getErrorCode());
            var unknown=assertThrows(CommonException.class,()->service.start(submission,98502,List.of("NOPE"),null,null));
            assertEquals(TestManagementErrorCode.MANUAL_REVIEW_CHECKS_INVALID,unknown.getErrorCode());
        }finally{cleanup(submission,digest);}
    }

    @Test void claudeBatchIsSubmittedOnceAndResumesAfterPause()throws Exception{
        var digest=sha("%PDF-defect-claude");var submission=submission(98503,"%PDF-defect-claude");UUID job=null;
        try{
            summary(submission,98503,FINGERPRINT);
            job=UUID.fromString(service.start(submission,98503,List.of("TYPO","EOL"),null,null).path("job").path("jobId").asText());
            final UUID started=job;
            await(()->"CLAUDE_WAITING".equals(job(submission,98503,started).path("progress").path("stage").asText()));
            assertEquals(1,submits.get());
            assertFalse(pageBodies.isEmpty());
            assertTrue(pageBodies.stream().allMatch(body->body.contains("\"typo\":false")),"page requests must turn off the Qwen typo check");
            service.pause(submission,98503,job);
            await(()->"PAUSED".equals(job(submission,98503,started).path("status").asText()));
            batchEnded=true;
            service.resume(submission,98503,job);
            var done=awaitDone(submission,98503,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(1,submits.get(),"the batch id is saved, so resume must not submit again");
            assertEquals("batch-test",done.path("output").path("claude").path("batchId").asText());
            var candidate=done.path("output").path("candidates").get(0);
            assertEquals("CLAUDE",candidate.path("type").asText());
            assertEquals(1,candidate.path("page").asInt());
            assertEquals("page 1 text",candidate.path("quote").asText());
            assertEquals(candidate.path("description").asText(),candidate.path("reason").asText());
        }finally{cleanup(submission,digest);}
    }

    @Test void partialBatchFailureMarksJobPartial()throws Exception{
        var digest=sha("%PDF-defect-partial");var submission=submission(98504,"%PDF-defect-partial");UUID job=null;
        try{
            summary(submission,98504,FINGERPRINT);
            chunkCount=2;resultFailure=true;batchEnded=true;
            job=UUID.fromString(service.start(submission,98504,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98504,job);
            assertEquals("PARTIAL",done.path("status").asText());
            assertEquals("CLAUDE_REFUSED",done.path("output").path("claude").path("failures").get(0).path("code").asText());
            assertEquals(1,done.path("output").path("candidates").size());
        }finally{batchEnded=false;cleanup(submission,digest);}
    }

    @Test void changedFingerprintFailsTheJob()throws Exception{
        var digest=sha("%PDF-defect-fingerprint");var submission=submission(98505,"%PDF-defect-fingerprint");UUID job=null;
        try{
            summary(submission,98505,FINGERPRINT);
            resultFingerprint="fp-other";batchEnded=true;
            job=UUID.fromString(service.start(submission,98505,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98505,job);
            assertEquals("FAILED",done.path("status").asText());
            assertEquals("FINGERPRINT_CHANGED",done.path("errorCode").asText());
            assertFalse(done.path("resumable").asBoolean());
        }finally{resultFingerprint=FINGERPRINT;batchEnded=false;cleanup(submission,digest);}
    }

    @Test void summaryOnlyChecksNeverCallClaudeAndProduceSummaryCandidates()throws Exception{
        var digest=sha("%PDF-defect-summary-only");var submission=submission(98506,"%PDF-defect-summary-only");UUID job=null;
        try{
            summary(submission,98506,FINGERPRINT);
            job=UUID.fromString(service.start(submission,98506,List.of("DOC_DOC"),null,null).path("job").path("jobId").asText());
            var done=awaitDone(submission,98506,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(0,submits.get());
            var candidates=done.path("output").path("candidates");
            var criteria=new ArrayList<String>();for(var c:candidates)criteria.add(c.path("criterionId").asText());
            assertTrue(criteria.contains("D-CON-05"));
            assertTrue(criteria.contains("REQUEST"));
            var difference=candidates.get(0);
            assertEquals("SUMMARY",difference.path("type").asText());
            assertEquals("v1",difference.path("quote").asText());
            // 판정: 대상·품질 특성·심각도를 저장하고, 기각하면 세 값을 비운다
            String id=difference.path("id").asText();
            var decided=service.decide(submission,98506,job,id,"CONFIRMED",null,List.of("[fixture.pdf p.1]"),"SECURITY","H");
            assertEquals("H",decided.path("job").path("decisions").path(id).path("severity").asText());
            assertEquals("SECURITY",decided.path("job").path("decisions").path(id).path("qualityCharacteristic").asText());
            assertEquals("[fixture.pdf p.1]",decided.path("job").path("decisions").path(id).path("targets").get(0).asText());
            var dismissed=service.decide(submission,98506,job,id,"DISMISSED",null,List.of("x"),"SECURITY","H");
            assertTrue(dismissed.path("job").path("decisions").path(id).path("severity").isNull());
            assertTrue(dismissed.path("job").path("decisions").path(id).path("targets").isNull());
        }finally{cleanup(submission,digest);}
    }

    /** 같은 후보 키: 페이지 번호·공백 차이·NFC/NFD 차이는 무시하고, 기준이나 문구가 다르면 다른 키다 */
    @Test void matchKeyIgnoresPageWhitespaceAndCompositionButNotText()throws Exception{
        var first=mapper.readTree("{\"criterionId\":\"D-DOC-16\",\"title\":\"t\",\"evidence\":{\"document\":[{\"page\":3,\"blockId\":\"3:1\",\"quote\":\"사용   설명서\\n\"}]}}");
        String decomposed=Normalizer.normalize("사용 설명서",Normalizer.Form.NFD);
        var moved=mapper.createObjectNode().put("criterionId","D-DOC-16").put("title","다른 제목");
        moved.putObject("evidence").putArray("document").addObject().put("page",9).put("blockId","9:4").put("quote"," "+decomposed+" ");
        assertEquals(ManualReviewService.matchKey(first),ManualReviewService.matchKey(moved));
        var otherCriterion=moved.deepCopy().put("criterionId","D-DOC-01");
        assertNotEquals(ManualReviewService.matchKey(first),ManualReviewService.matchKey(otherCriterion));
        var otherText=mapper.readTree("{\"criterionId\":\"D-DOC-16\",\"title\":\"t\",\"evidence\":{\"document\":[{\"page\":3,\"blockId\":\"3:1\",\"quote\":\"설명서 사용\"}]}}");
        assertNotEquals(ManualReviewService.matchKey(first),ManualReviewService.matchKey(otherText));
        // 문서 근거가 없으면(요약 후보) 제목이 대표 문구다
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
        var digest=sha("%PDF-defect-history");var submission=submission(98507,"%PDF-defect-history");
        var other=submission(98508,"%PDF-defect-history");UUID first=null,second=null,third=null;
        try{
            summary(submission,98507,FINGERPRINT);summary(other,98508,FINGERPRINT);
            batchEnded=true;
            first=runTypo(submission,98507);
            service.decide(submission,98507,first,"c-cand-1","DISMISSED",null);
            var otherJob=runTypo(other,98508);
            service.decide(other,98508,otherJob,"c-cand-1","CONFIRMED",null,List.of("다른 제출"),"SECURITY","H");

            second=runTypo(submission,98507);
            var candidate=job(submission,98507,second).path("output").path("candidates").get(0);
            assertEquals(24,candidate.path("matchKey").asText().length());
            assertEquals("DISMISSED",candidate.path("previousDecision").path("decision").asText());
            assertEquals(first.toString(),candidate.path("previousDecision").path("jobId").asText());
            assertFalse(candidate.path("previousDecision").path("decidedAt").isMissingNode());
            var context=mapper.readTree(lastSubmit).path("context").path("previousDecisions");
            assertEquals(1,context.size(),"only the same submission's decisions are in the context");
            assertEquals("DISMISSED",context.get(0).path("decision").asText());
            assertEquals("D-DOC-16",context.get(0).path("criterionId").asText());
            assertEquals("page 1 text",context.get(0).path("quote").asText());

            // 판정을 바꾼 뒤 이어하기: 제출 때 맥락으로 계속하고, 결과의 이전 판정은 바뀐 뒤 기준이다
            batchEnded=false;
            third=UUID.fromString(service.start(submission,98507,List.of("TYPO"),null,null).path("job").path("jobId").asText());
            final UUID started=third;
            await(()->"CLAUDE_WAITING".equals(job(submission,98507,started).path("progress").path("stage").asText()));
            int before=submits.get();
            service.pause(submission,98507,third);
            await(()->"PAUSED".equals(job(submission,98507,started).path("status").asText()));
            service.decide(submission,98507,first,"c-cand-1","CONFIRMED",null,null,"USABILITY","M");
            batchEnded=true;
            service.resume(submission,98507,third);
            var done=awaitDone(submission,98507,third);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(before,submits.get(),"resume must not submit again or fail on the changed decision");
            assertEquals("CONFIRMED",done.path("output").path("candidates").get(0).path("previousDecision").path("decision").asText());
            assertFalse(done.path("output").path("options").has("previousDecisions"));
        }finally{batchEnded=false;cleanup(submission,digest);cleanup(other,digest);}
    }

    /** 맥락 테스트용: TYPO 만 검사하는 작업을 끝까지 돌리고 작업 id 를 돌려준다 */
    private UUID runTypo(UUID submission,long member)throws Exception{
        var job=UUID.fromString(service.start(submission,member,List.of("TYPO"),null,null).path("job").path("jobId").asText());
        assertEquals("COMPLETED",awaitDone(submission,member,job).path("status").asText());
        return job;
    }
}
