package com.autotest.test_management_service.application.service;

import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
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

@SpringBootTest(properties={"execution.worker.enabled=false","product-description.internal-token=test-token","s3.enabled=false","s3.access-key=test","s3.secret-key=test","playwright.credentials-key-file=./build/test-playwright/credentials.key"})
class ManualReviewPageCacheIntegrationTest {
    static final String EXTRACTOR="c".repeat(64);
    static final ObjectMapper mapper=new ObjectMapper();
    static final HttpServer processor;
    static final ExecutorService threads=Executors.newCachedThreadPool();
    /** 검토 서비스가 받은 호출 순서. pages:N 은 OCR 경로, review:N 은 저장된 추출 결과 경로 */
    static final List<String> calls=new CopyOnWriteArrayList<>();
    static final List<String> reviewBodies=new CopyOnWriteArrayList<>();
    static volatile boolean poisonExtraction=false;   // NUL 문자는 jsonb 에 저장되지 않아 캐시 쓰기만 실패한다
    static volatile boolean omitExtractor=false;      // 구버전 검토 서비스 응답
    static {
        try {
            processor=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            processor.setExecutor(threads);
            processor.createContext("/",exchange->{
                String path=exchange.getRequestURI().getPath(),body="{}";
                byte[] request=exchange.getRequestBody().readAllBytes();
                assertEquals("test-token",exchange.getRequestHeaders().getFirst("X-Internal-Token"));
                if(path.endsWith("/prepare")){
                    String extractor=omitExtractor?"":",\"extractorVersion\":\""+EXTRACTOR+"\"";
                    body="{\"totalPages\":2,\"processorVersion\":\"fixture-v2\""+extractor+"}";
                }
                else if(path.endsWith("/close")) body="{\"stopped\":true}";
                else if(path.contains("/pages/")){
                    String[] parts=path.split("/");int page=Integer.parseInt(parts[5]);boolean review=path.endsWith("/review");
                    calls.add((review?"review:":"pages:")+page);
                    String extraction;
                    if(review){
                        reviewBodies.add(new String(request,StandardCharsets.UTF_8));
                        extraction=mapper.readTree(request).path("extraction").toString();
                    } else {
                        String text=poisonExtraction?"bad\\u0000text":"page "+page+" text";
                        extraction="{\"blocks\":[{\"page\":"+page+",\"blockId\":\""+page+":0\",\"text\":\""+text+"\",\"bbox\":null,\"source\":\"PDF_TEXT\"}],"
                            +"\"pageCount\":2,\"emptyPages\":[],\"nativePages\":["+page+"],\"ocrPages\":[],\"imagePages\":[]}";
                    }
                    body="{\"status\":\"COMPLETED\",\"page\":"+page+",\"pageCount\":2,\"failedChunks\":0,\"reviewedChunks\":1,\"retriedChunks\":0,"
                        +"\"blockCount\":1,\"nativePageCount\":1,\"ocrPageCount\":0,\"emptyPages\":[],\"extractedCharacterCount\":10,"
                        +"\"catalogVersion\":\"fixture-v1\",\"catalogProducts\":[\"Windows 10\"],\"warnings\":[],\"candidates\":[],\"extraction\":"+extraction+"}";
                }
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                try{exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}catch(java.io.IOException ignored){}finally{exchange.close();}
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
        calls.clear();reviewBodies.clear();
        return submission;
    }
    private JsonNode awaitDone(UUID submission,long member,UUID job)throws InterruptedException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);JsonNode done;
        do{done=service.get(submission,member,job).path("job");if(!done.path("status").asText().equals("RUNNING"))break;Thread.sleep(30);}while(System.nanoTime()<deadline);
        return done;
    }
    private void cleanup(UUID submission,UUID job,String digest){
        if(job!=null){jdbc.update("DELETE FROM manual_review_pages WHERE job_id=?",job);jdbc.update("DELETE FROM manual_review_jobs WHERE job_id=?",job);}
        jdbc.update("DELETE FROM document_page_extractions WHERE sha256=?",digest);
        jdbc.update("DELETE FROM submission_files WHERE submission_id=?",submission);jdbc.update("DELETE FROM submissions WHERE submission_id=?",submission);
    }

    @Test void cacheMissRunsOcrStoresExtractionAndKeepsItOutOfPageOutput()throws Exception{
        var digest=sha("%PDF-cache-miss");var submission=submission(98301,"%PDF-cache-miss");UUID job=null;
        try{
            job=UUID.fromString(service.start(submission,98301).path("job").path("jobId").asText());
            var done=awaitDone(submission,98301,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(List.of("pages:1","pages:2"),calls);
            assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM document_page_extractions WHERE sha256=? AND extractor_version=?",Integer.class,digest,EXTRACTOR));
            assertEquals(2,service.cachedPages(digest,EXTRACTOR).size());
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM manual_review_pages WHERE job_id=? AND output::text LIKE ?",Integer.class,job,"%extraction%"));
            assertFalse(done.path("output").toString().contains("\"extraction\""));
        }finally{cleanup(submission,job,digest);}
    }

    @Test void cacheHitReviewsStoredExtractionWithoutOcr()throws Exception{
        var digest=sha("%PDF-cache-hit");var submission=submission(98302,"%PDF-cache-hit");UUID job=null;
        try{
            for(int page=1;page<=2;page++)jdbc.update("INSERT INTO document_page_extractions(sha256,extractor_version,page_no,page_count,extraction) VALUES(?,?,?,2,?::jsonb)",digest,EXTRACTOR,page,
                "{\"blocks\":[{\"page\":"+page+",\"blockId\":\""+page+":0\",\"text\":\"cached page "+page+" text\",\"bbox\":null,\"source\":\"PDF_TEXT\"}],"
                +"\"pageCount\":2,\"emptyPages\":[],\"nativePages\":["+page+"],\"ocrPages\":[],\"imagePages\":[]}");
            job=UUID.fromString(service.start(submission,98302).path("job").path("jobId").asText());
            var done=awaitDone(submission,98302,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(List.of("review:1","review:2"),calls);
            assertTrue(reviewBodies.getFirst().contains("cached page 1 text"));
            assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM document_page_extractions WHERE sha256=?",Integer.class,digest));
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM manual_review_pages WHERE job_id=? AND output::text LIKE ?",Integer.class,job,"%extraction%"));
        }finally{cleanup(submission,job,digest);}
    }

    @Test void cacheWriteFailureDoesNotFailThePage()throws Exception{
        var digest=sha("%PDF-cache-write");var submission=submission(98303,"%PDF-cache-write");UUID job=null;
        poisonExtraction=true;
        try{
            job=UUID.fromString(service.start(submission,98303).path("job").path("jobId").asText());
            var done=awaitDone(submission,98303,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(List.of("pages:1","pages:2"),calls);
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM document_page_extractions WHERE sha256=?",Integer.class,digest));
            assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM manual_review_pages WHERE job_id=? AND complete",Integer.class,job));
        }finally{poisonExtraction=false;cleanup(submission,job,digest);}
    }

    @Test void processorWithoutExtractorVersionKeepsTheOriginalPath()throws Exception{
        var digest=sha("%PDF-cache-legacy");var submission=submission(98304,"%PDF-cache-legacy");UUID job=null;
        omitExtractor=true;
        try{
            job=UUID.fromString(service.start(submission,98304).path("job").path("jobId").asText());
            var done=awaitDone(submission,98304,job);
            assertEquals("COMPLETED",done.path("status").asText());
            assertEquals(List.of("pages:1","pages:2"),calls);
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM document_page_extractions WHERE sha256=?",Integer.class,digest));
        }finally{omitExtractor=false;cleanup(submission,job,digest);}
    }
}
