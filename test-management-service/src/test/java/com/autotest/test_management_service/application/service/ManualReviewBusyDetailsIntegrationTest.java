package com.autotest.test_management_service.application.service;

import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 2026-11-30 운영 결함: 다른 작업이 검토 서비스를 잡고 있을 때 "다른 매뉴얼을 분석 중입니다"만 보여 사용자가 무엇이 막는지,
 * 언제 풀리는지 알 수 없었다. 또 '중단 확인 재시도'·재시작마다 15분 자동 정리 시계가 처음부터 다시 시작됐다.
 */
@SpringBootTest(properties={"execution.worker.enabled=false","product-description.internal-token=test-token","s3.enabled=false","s3.access-key=test","s3.secret-key=test",
    "playwright.credentials-key-file=./build/test-playwright/credentials.key","manual-review.reclaim-delay-ms=3600000"})
@AutoConfigureMockMvc
class ManualReviewBusyDetailsIntegrationTest {
    /** 떠 있지만 중단은 확인해 주지 않는 검토 서비스(PAUSING 이 남아 있는 상황) */
    static final HttpServer processor;
    static {
        try {
            processor=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            processor.createContext("/",exchange->{
                byte[] body=(exchange.getRequestURI().getPath().endsWith("/close")?"{\"stopped\":false}":"{}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);exchange.close();
            });
            processor.start();
        } catch(Exception e){throw new ExceptionInInitializerError(e);}
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry){
        registry.add("MANUAL_REVIEW_SERVICE_URL",()->"http://127.0.0.1:"+processor.getAddress().getPort());
        registry.add("spring.datasource.url",()->{
            String url=System.getenv().getOrDefault("AUTOTEST_TEST_DATABASE_URL","jdbc:postgresql://localhost:5432/autotest_test");
            if(!URI.create(url.substring(5)).getPath().endsWith("_test"))throw new IllegalStateException("An isolated *_test database is required");return url;
        });
    }
    @AfterAll static void close(){processor.stop(0);}
    static final long OWNER=98401, OTHER=98402;
    @Autowired JdbcTemplate jdbc;
    @Autowired ManualReviewService service;
    @Autowired MockMvc mvc;
    @MockBean FileStoragePort storage;
    final List<UUID> created=new ArrayList<>();

    @BeforeEach void storage(){
        when(storage.load(any())).thenAnswer(call->new ByteArrayInputStream("%PDF-fixture".getBytes(StandardCharsets.US_ASCII)));
    }
    @AfterEach void cleanup(){
        for(var submission:created){
            jdbc.update("DELETE FROM manual_review_jobs WHERE submission_id=?",submission);
            jdbc.update("DELETE FROM submission_files WHERE submission_id=?",submission);
            jdbc.update("DELETE FROM submissions WHERE submission_id=?",submission);
        }
    }
    UUID submission(long member,String filename){
        var submission=UUID.randomUUID();created.add(submission);
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES(?,?,1,'PARSED',now())",submission,member);
        jdbc.update("INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,mime_type,stored_path,extracted_text,status,uploaded_at) VALUES(?,?,'MANUAL','PDF','PDF',?,'application/pdf','local:fixture','fixture source','PARSED',now())",
            UUID.randomUUID(),submission,filename);
        return submission;
    }
    UUID pausing(UUID submission,long member,String age){
        var job=UUID.randomUUID();
        var file=jdbc.queryForObject("SELECT file_id FROM submission_files WHERE submission_id=?",UUID.class,submission);
        jdbc.update("INSERT INTO manual_review_jobs(job_id,submission_id,member_id,manual_file_id,filename,document_hash,status,as_of,stage,error_code,attempt_started_at,updated_at,current_page,total_pages) "
            +"VALUES(?,?,?,?,'secret-plan.pdf',?,'PAUSING',current_date,'PAUSING','STOP_NOT_CONFIRMED',now()-?::interval,now()-?::interval,3,12)",job,submission,member,file,"0".repeat(64),age,age);
        return job;
    }

    @Test void anotherUsersJobIsDescribedWithoutRevealingItsDocument()throws Exception{
        pausing(submission(OTHER,"secret-plan.pdf"),OTHER,"1 minute");
        var mine=submission(OWNER,"mine.pdf");
        mvc.perform(post("/api/submissions/{id}/manual-reviews",mine).header("X-Member-Id",OWNER))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MANUAL_REVIEW_BUSY"))
            .andExpect(jsonPath("$.details.activeJobMine").value(false))
            .andExpect(jsonPath("$.details.activeStatus").value("PAUSING"))
            .andExpect(jsonPath("$.details.activeCurrentPage").value(3)).andExpect(jsonPath("$.details.activeTotalPages").value(12))
            .andExpect(jsonPath("$.details.activeReleaseAt").exists())
            .andExpect(jsonPath("$.details.activeFilename").doesNotExist())
            .andExpect(jsonPath("$.details.activeSubmissionId").doesNotExist())
            .andExpect(jsonPath("$.details.activeJobId").doesNotExist());
        // 버튼을 누르기 전에도 화면이 알 수 있어야 한다
        var view=service.get(mine,OWNER,null);
        assertFalse(view.path("activeElsewhere").path("activeJobMine").asBoolean(true));
        assertFalse(view.path("activeElsewhere").has("activeFilename"));
    }

    @Test void myJobInAnotherSubmissionIsNamedSoICanStopIt()throws Exception{
        var elsewhere=submission(OWNER,"first.pdf");
        var job=pausing(elsewhere,OWNER,"1 minute");
        var current=submission(OWNER,"second.pdf");
        mvc.perform(post("/api/submissions/{id}/manual-reviews",current).header("X-Member-Id",OWNER))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.details.activeJobMine").value(true))
            .andExpect(jsonPath("$.details.activeJobId").value(job.toString()))
            .andExpect(jsonPath("$.details.activeSubmissionId").value(elsewhere.toString()))
            .andExpect(jsonPath("$.details.activeFilename").value("secret-plan.pdf"));
        // 같은 문서 세트의 작업은 이미 이력에 보이므로 activeElsewhere 로 다시 알리지 않는다
        assertTrue(service.get(elsewhere,OWNER,null).path("activeElsewhere").isNull());
    }

    @Test void retryingTheStopDoesNotRestartTheAutomaticReleaseClock(){
        var submission=submission(OWNER,"retry.pdf");
        var job=pausing(submission,OWNER,"10 minutes");
        var before=jdbc.queryForObject("SELECT updated_at FROM manual_review_jobs WHERE job_id=?",java.sql.Timestamp.class,job);
        service.pause(submission,OWNER,job);
        service.recover();
        assertEquals("PAUSING",jdbc.queryForObject("SELECT status FROM manual_review_jobs WHERE job_id=?",String.class,job));
        assertEquals(before,jdbc.queryForObject("SELECT updated_at FROM manual_review_jobs WHERE job_id=?",java.sql.Timestamp.class,job),
            "중단 확인 재시도·재시작이 15분 자동 정리 시계를 되돌리면 안 된다");
    }

    @Test void noBlockerMeansNoDetails(){
        var submission=submission(OWNER,"free.pdf");
        assertNull(service.blocker(OWNER));
        assertTrue(service.get(submission,OWNER,null).path("activeElsewhere").isNull());
    }
}
