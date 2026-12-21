package com.autotest.test_management_service.application.service;

import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.autotest.test_management_service.domain.submission.StoredPath;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * 08 회귀: 리포트 업로드→분해→저장(차수 이력), 패치 문서 업로드→이전 판(01 문서·직전 패치 판)과 대조, 다시 대조, 입력 조건.
 * 검토 서비스는 가짜 HTTP 서버, 파일 저장소는 메모리로 대신한다.
 */
@SpringBootTest(properties={"execution.worker.enabled=false","product-description.internal-token=test-token","s3.enabled=false","s3.access-key=test","s3.secret-key=test","playwright.credentials-key-file=./build/test-playwright/credentials.key"})
class RegressionIntegrationTest {
    static final ObjectMapper mapper=new ObjectMapper();
    static final ExecutorService threads=Executors.newCachedThreadPool();
    static final HttpServer processor;
    static final List<JsonNode> checkBodies=new CopyOnWriteArrayList<>();
    static volatile String reportAnswer="{}";
    static volatile int checkStatus=200;
    static {
        try{
            processor=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            processor.setExecutor(threads);
            processor.createContext("/",exchange->{
                String path=exchange.getRequestURI().getPath();
                var request=mapper.readTree(exchange.getRequestBody().readAllBytes());
                assertEquals("test-token",exchange.getRequestHeaders().getFirst("X-Internal-Token"));
                String body;int status=200;
                if(path.equals("/regression/reports"))body=reportAnswer;
                else if(path.equals("/regression/document-checks")){
                    checkBodies.add(request);status=checkStatus;
                    body=status==200?"{\"checks\":[{\"defectId\":\"D-1\",\"verdict\":\"FIXED\",\"source\":\"CLAUDE\"}],\"newCandidates\":[],\"diff\":{\"summary\":{}}}":"{\"detail\":\"CLAUDE_RATE_LIMIT\"}";
                }else{body="{}";status=404;}
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                try{exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);}
                catch(java.io.IOException ignored){}finally{exchange.close();}
            });
            processor.start();
        }catch(Exception e){throw new ExceptionInInitializerError(e);}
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
    @Autowired RegressionService service;
    @MockBean FileStoragePort storage;
    final Map<String,byte[]> files=new ConcurrentHashMap<>();

    @BeforeEach void storage()throws Exception{
        checkBodies.clear();checkStatus=200;
        when(storage.store(any(),anyString(),anyString())).thenAnswer(call->{
            String key="mem:"+UUID.randomUUID();files.put(key,((java.io.InputStream)call.getArgument(0)).readAllBytes());return new StoredPath(key);});
        when(storage.load(any())).thenAnswer(call->new ByteArrayInputStream(files.get(((StoredPath)call.getArgument(0)).value())));
    }
    private UUID submission(long member,String manual){
        var submission=UUID.randomUUID();
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES(?,?,1,'PARSED',now())",submission,member);
        if(manual!=null)jdbc.update("INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,mime_type,stored_path,extracted_text,status,uploaded_at) VALUES(?,?,'MANUAL','PDF','PDF','manual-v1.txt','text/plain','local:fixture',?,'PARSED',now())",
            UUID.randomUUID(),submission,manual);
        return submission;
    }
    private void cleanup(UUID submission){
        for(var table:List.of("regression_checks","regression_artifacts","regression_defects","regression_reports","submission_files"))
            jdbc.update("DELETE FROM "+table+" WHERE submission_id=?",submission);
        jdbc.update("DELETE FROM submissions WHERE submission_id=?",submission);
    }
    private static MockMultipartFile txt(String name,String text){return new MockMultipartFile("file",name,"text/plain",text.getBytes(StandardCharsets.UTF_8));}
    private void await(BooleanSupplier condition)throws InterruptedException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(!condition.getAsBoolean()&&System.nanoTime()<deadline)Thread.sleep(30);
        assertTrue(condition.getAsBoolean(),"condition not reached in time");
    }
    private JsonNode report(UUID submission,long member,String id){
        for(var r:service.view(submission,member).path("reports"))if(r.path("reportId").asText().equals(id))return r;
        return mapper.createObjectNode();
    }
    private JsonNode defects(String json)throws Exception{return mapper.readTree(json);}

    @Test void reportRoundsBuildTheLedgerWithHistory()throws Exception{
        var submission=submission(98701,null);
        try{
            reportAnswer="{\"defects\":[{\"defectId\":\"D-1\",\"target\":\"MANUAL\"}],\"model\":\"claude-test\"}";
            String first=service.uploadReport(submission,98701,txt("2차.txt","D-1 오탈자 업체 응답: 수정 완료"),2).path("reportId").asText();
            await(()->"PARSED".equals(report(submission,98701,first).path("status").asText()));
            assertEquals("D-1",report(submission,98701,first).path("proposal").path("defects").get(0).path("defectId").asText());
            service.confirmReport(submission,98701,UUID.fromString(first),defects(
                "[{\"defectId\":\"D-1\",\"target\":\"MANUAL\",\"documentQuote\":\"입려\",\"vendorStatus\":\"FIXED\",\"vendorResponse\":\"수정 완료\"},"
                +"{\"defectId\":\"D-2\",\"target\":\"WEIRD\",\"vendorStatus\":\"?\"}]"));
            // 같은 리포트를 다시 저장해도 이력이 두 줄이 되지 않는다
            service.confirmReport(submission,98701,UUID.fromString(first),defects("[{\"defectId\":\"D-1\",\"target\":\"MANUAL\",\"documentQuote\":\"입려\",\"vendorStatus\":\"FIXED\",\"vendorResponse\":\"수정 완료\"}]"));
            // 앞선 1차 리포트를 나중에 올려도 최신 업체 응답은 2차 것으로 남는다
            String older=service.uploadReport(submission,98701,txt("1차.txt","D-1 오탈자"),1).path("reportId").asText();
            await(()->"PARSED".equals(report(submission,98701,older).path("status").asText()));
            var view=service.confirmReport(submission,98701,UUID.fromString(older),defects("[{\"defectId\":\"D-1\",\"target\":\"MANUAL\",\"vendorStatus\":\"NO_RESPONSE\"}]"));
            var ledger=view.path("defects");
            assertEquals(2,ledger.size());
            var d1=ledger.get(0);
            assertEquals(List.of(2,1),List.of(d1.path("history").get(0).path("round").asInt(),d1.path("history").get(1).path("round").asInt()));
            assertEquals(2,d1.path("history").size());
            assertEquals(List.of(2,"FIXED"),List.of(d1.path("latestRound").asInt(),d1.path("vendorStatus").asText()));
            assertEquals(List.of("UNKNOWN","NO_RESPONSE"),List.of(ledger.get(1).path("target").asText(),ledger.get(1).path("vendorStatus").asText()));
            var duplicate=assertThrows(ProductDescriptionException.class,()->service.confirmReport(submission,98701,UUID.fromString(first),defects("[{\"defectId\":\"D-1\"},{\"defectId\":\"D-1\"}]")));
            assertEquals("REGRESSION_DEFECT_ID_INVALID",duplicate.code());
        }finally{cleanup(submission);}
    }

    @Test void patchedManualIsComparedWithThePreviousEdition()throws Exception{
        var submission=submission(98702,"3.2 로그인\n\n비밀번호를 입려하세요.");
        try{
            var noDefects=assertThrows(ProductDescriptionException.class,()->service.uploadArtifact(submission,98702,txt("manual-v2.txt","x"),"MANUAL"));
            assertEquals("REGRESSION_DEFECTS_REQUIRED",noDefects.code());
            jdbc.update("INSERT INTO regression_defects(submission_id,defect_id,member_id,target,document_quote,latest_round,vendor_status) VALUES(?,'D-1',98702,'MANUAL','입려',2,'FIXED')",submission);
            var noBase=assertThrows(ProductDescriptionException.class,()->service.uploadArtifact(submission,98702,txt("pd.txt","x"),"PRODUCT_DESCRIPTION"));
            assertEquals("REGRESSION_BASE_REQUIRED",noBase.code());

            var first=service.uploadArtifact(submission,98702,txt("manual-v2.txt","3.2 로그인\n\n비밀번호를 입력하세요."),"MANUAL");
            await(()->service.view(submission,98702).path("checks").path(0).path("status").asText().equals("COMPLETED"));
            var body=checkBodies.get(0);
            assertEquals("이전M-2",body.path("oldBlocks").get(1).path("blockId").asText());
            assertEquals("비밀번호를 입려하세요.",body.path("oldBlocks").get(1).path("text").asText());
            assertEquals(List.of("M-2","비밀번호를 입력하세요."),List.of(body.path("newBlocks").get(1).path("blockId").asText(),body.path("newBlocks").get(1).path("text").asText()));
            assertEquals("입려",body.path("defects").get(0).path("documentQuote").asText());
            var view=service.view(submission,98702);
            assertEquals(List.of(2,"1판(01 자료) manual-v1.txt"),List.of(view.path("checks").get(0).path("version").asInt(),view.path("checks").get(0).path("previousLabel").asText()));
            assertEquals("FIXED",view.path("checks").get(0).path("result").path("checks").get(0).path("verdict").asText());

            // 다음 패치는 직전 패치 판(2판)과 비교한다. 서비스 오류는 실패로 남고, 같은 판을 다시 대조할 수 있다
            checkStatus=429;
            var second=service.uploadArtifact(submission,98702,txt("manual-v3.txt","3.2 로그인 화면\n\n비밀번호를 입력하세요."),"MANUAL");
            await(()->service.view(submission,98702).path("checks").path(0).path("status").asText().equals("FAILED"));
            assertEquals("CLAUDE_RATE_LIMIT",service.view(submission,98702).path("checks").get(0).path("errorCode").asText());
            assertEquals("2판 manual-v2.txt",service.view(submission,98702).path("checks").get(0).path("previousLabel").asText());
            assertEquals("3.2 로그인",checkBodies.get(1).path("oldBlocks").get(0).path("text").asText());
            checkStatus=200;
            service.recheck(submission,98702,UUID.fromString(second.path("artifactId").asText()));
            await(()->service.view(submission,98702).path("checks").path(0).path("status").asText().equals("COMPLETED"));
            assertEquals(3,checkBodies.size());
            assertEquals("3.2 로그인",checkBodies.get(2).path("oldBlocks").get(0).path("text").asText());
            assertEquals(List.of(2,3),List.of(service.view(submission,98702).path("artifacts").get(0).path("version").asInt(),service.view(submission,98702).path("artifacts").get(1).path("version").asInt()));
            assertNotNull(first.path("checkId").asText());
            var foreign=assertThrows(Exception.class,()->service.view(submission,98799));
            assertNotNull(foreign);
        }finally{cleanup(submission);}
    }

    @Test void eachManualFileKeepsItsOwnEditions()throws Exception{
        // 매뉴얼이 사용자용·관리자용 두 파일이면 패치 판을 파일마다 센다(2판·3판…), 이전 판도 같은 파일에서 찾는다
        var submission=submission(98703,"사용자 매뉴얼\n\n로그인 화면입니다.");
        UUID admin=UUID.randomUUID();
        jdbc.update("INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,mime_type,stored_path,extracted_text,status,uploaded_at) VALUES(?,?,'MANUAL','PDF','PDF','admin-v1.txt','text/plain','local:fixture',?,'PARSED',now()+interval '1 minute')",
            admin,submission,"관리자 매뉴얼\n\n사용자 관리 화면입니다.");
        try{
            jdbc.update("INSERT INTO regression_defects(submission_id,defect_id,member_id,target,document_quote,latest_round,vendor_status) VALUES(?,'D-1',98703,'MANUAL','화면',2,'FIXED')",submission);
            var which=assertThrows(ProductDescriptionException.class,()->service.uploadArtifact(submission,98703,txt("x.txt","x"),"MANUAL"));
            assertEquals("REGRESSION_SOURCE_REQUIRED",which.code());
            var foreign=assertThrows(ProductDescriptionException.class,()->service.uploadArtifact(submission,98703,txt("x.txt","x"),"MANUAL",UUID.randomUUID()));
            assertEquals("REGRESSION_SOURCE_INVALID",foreign.code());
            assertEquals(2,service.view(submission,98703).path("sourceFiles").size());

            service.uploadArtifact(submission,98703,txt("admin-v2.txt","관리자 매뉴얼\n\n사용자 관리 화면."),"MANUAL",admin);
            await(()->service.view(submission,98703).path("checks").path(0).path("status").asText().equals("COMPLETED"));
            assertEquals("1판(01 자료) admin-v1.txt",service.view(submission,98703).path("checks").get(0).path("previousLabel").asText());
            assertEquals("관리자 매뉴얼",checkBodies.get(0).path("oldBlocks").get(0).path("text").asText());

            UUID user=jdbc.queryForObject("SELECT file_id FROM submission_files WHERE submission_id=? AND original_filename='manual-v1.txt'",UUID.class,submission);
            service.uploadArtifact(submission,98703,txt("user-v2.txt","사용자 매뉴얼\n\n로그인 화면."),"MANUAL",user);
            await(()->service.view(submission,98703).path("checks").path(0).path("status").asText().equals("COMPLETED")&&service.view(submission,98703).path("checks").size()==2);
            var latest=service.view(submission,98703).path("checks").get(0);
            assertEquals(List.of(2,"1판(01 자료) manual-v1.txt"),List.of(latest.path("version").asInt(),latest.path("previousLabel").asText()));

            service.uploadArtifact(submission,98703,txt("admin-v3.txt","관리자 매뉴얼\n\n사용자 관리 화면입니다."),"MANUAL",admin);
            await(()->service.view(submission,98703).path("checks").size()==3&&service.view(submission,98703).path("checks").path(0).path("status").asText().equals("COMPLETED"));
            latest=service.view(submission,98703).path("checks").get(0);
            assertEquals(List.of(3,"2판 admin-v2.txt"),List.of(latest.path("version").asInt(),latest.path("previousLabel").asText()));
            var editions=new java.util.ArrayList<String>();
            for(var a:service.view(submission,98703).path("artifacts"))editions.add(a.path("sourceFilename").asText()+":"+a.path("version").asInt());
            assertEquals(List.of("manual-v1.txt:2","admin-v1.txt:2","admin-v1.txt:3"),editions);
        }finally{cleanup(submission);}
    }
}
