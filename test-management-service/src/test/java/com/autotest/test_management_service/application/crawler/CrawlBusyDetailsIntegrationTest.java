package com.autotest.test_management_service.application.crawler;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

/** 수집·테스트 작업이 겹쳐 거절될 때 무엇과 겹쳤는지, 언제 자동 정리되는지 응답에 담는다(다른 사용자 문서는 숨김) */
@SpringBootTest(properties = {"s3.enabled=false", "s3.access-key=test", "s3.secret-key=test",
        "product-description.internal-token=local-check-test",
        "playwright.credentials-key-file=./build/test-playwright/credentials.key"})
@Transactional
class CrawlBusyDetailsIntegrationTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> {
            String url = System.getenv().getOrDefault("AUTOTEST_TEST_DATABASE_URL", "jdbc:postgresql://localhost:5432/autotest_test");
            if (!URI.create(url.substring(5)).getPath().endsWith("_test")) throw new IllegalStateException("An isolated *_test database is required");
            return url;
        });
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired RemoteCrawlService remote;

    UUID submission(long member) {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES (?,?,1,'PARSED',now())", id, member);
        return id;
    }
    UUID job(UUID submission, long member, String status, String mode) {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,status,setup_snapshot,document_digest,execution_mode,purpose,lease_expires_at) "
                + "VALUES (?,?,?,?,'{}'::jsonb,'test',?,'CRAWL',now()+interval '45 seconds')", id, submission, member, status, mode);
        return id;
    }

    @Test void anotherUsersLocalRunIsDescribedWithoutItsDocument() {
        job(submission(8501), 8501, "RUNNING", "LOCAL");
        var mine = submission(8502);
        var details = remote.alreadyActive(8502, mine, null, "LOCAL").getDetails();
        assertEquals(false, details.get("activeJobMine"));
        assertEquals("LOCAL", details.get("activeScope"));
        assertEquals("RUNNING", details.get("activeStatus"));
        assertNotNull(details.get("activeReleaseAt"), "임대가 끝나면 자동 정리되는 시각을 알려 준다");
        assertFalse(details.containsKey("activeSubmissionId"));
        assertFalse(details.containsKey("activeJobId"));
    }

    @Test void myOwnRunOnTheSameSubmissionIsIdentified() {
        var submission = submission(8503);
        var job = job(submission, 8503, "QUEUED", "LOCAL");
        var details = remote.alreadyActive(8503, submission, null, "LOCAL").getDetails();
        assertEquals(true, details.get("activeJobMine"));
        assertEquals("SUBMISSION", details.get("activeScope"));
        assertEquals(job.toString(), details.get("activeJobId"));
        assertEquals(submission.toString(), details.get("activeSubmissionId"));
    }

    @Test void remoteRunsDoNotBlockOnOtherUsersLocalRuns() {
        job(submission(8504), 8504, "RUNNING", "LOCAL");
        var details = remote.alreadyActive(8505, submission(8505), UUID.randomUUID(), "REMOTE").getDetails();
        assertNull(details, "원격 실행은 로컬 실행기 잠금과 무관하므로 그 작업을 원인으로 대면 안 된다");
    }
}
