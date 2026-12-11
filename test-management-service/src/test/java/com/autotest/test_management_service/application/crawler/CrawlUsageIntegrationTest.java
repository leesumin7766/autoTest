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

/** 02 수집을 03·04·06 에 쓸지(정상 종료는 자동, 미완료는 사용자가 고름)와 지우기 규칙 */
@SpringBootTest(properties = {"s3.enabled=false", "s3.access-key=test", "s3.secret-key=test",
        "product-description.internal-token=local-check-test",
        "playwright.credentials-key-file=./build/test-playwright/credentials.key"})
@Transactional
class CrawlUsageIntegrationTest {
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
    UUID crawl(UUID submission, long member, String status, String coverage) {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,status,setup_snapshot,document_digest,execution_mode,purpose,crawl_result,lease_expires_at) "
                + "VALUES (?,?,?,?,'{}'::jsonb,'test','LOCAL','CRAWL',jsonb_build_object('coverageStatus',?::text),now()+interval '45 seconds')", id, submission, member, status, coverage);
        return id;
    }
    boolean usable(UUID job) {
        return jdbc.queryForObject("SELECT " + CrawlUsage.usable("") + " FROM playwright_crawl_jobs WHERE job_id=?", Boolean.class, job);
    }
    String code(Runnable call) {
        return assertThrows(com.autotest.test_management_service.application.productdescription.ProductDescriptionException.class, call::run).code();
    }

    @Test void normalEndIsUsedButIncompleteWaitsForTheUser() {
        var submission = submission(8601);
        var complete = crawl(submission, 8601, "COMPLETED", "COMPLETE");
        var incomplete = crawl(submission, 8601, "COMPLETED", "INCOMPLETE");
        var canceled = crawl(submission, 8601, "CANCELED", "INCOMPLETE");
        assertTrue(usable(complete));
        assertFalse(usable(incomplete), "미완료 수집은 사용자가 고르기 전에는 쓰지 않는다");
        assertFalse(usable(canceled));
        remote.usage(submission, 8601, incomplete, true);
        assertTrue(usable(incomplete));
        remote.usage(submission, 8601, complete, false);
        assertFalse(usable(complete), "정상 수집도 '사용 안 함'을 고르면 빠진다");
        assertEquals("CRAWL_NOT_FOUND", code(() -> remote.usage(submission, 8601, canceled, true)), "중단·실패 수집은 사용으로 바꿀 수 없다");
        var view = remote.status(submission, 8601).path("job");
        assertEquals(canceled.toString(), view.path("jobId").asText());
        assertFalse(view.path("usable").asBoolean());
    }

    @Test void deleteRefusesRunningAndUsedCrawlsAndRemovesScreens() {
        var submission = submission(8602);
        var running = crawl(submission, 8602, "RUNNING", "INCOMPLETE");
        assertEquals("CRAWL_ACTIVE", code(() -> remote.delete(submission, 8602, running)));
        jdbc.update("UPDATE playwright_crawl_jobs SET status='CANCELED' WHERE job_id=?", running);
        var used = crawl(submission, 8602, "COMPLETED", "COMPLETE");
        jdbc.update("UPDATE playwright_crawl_jobs SET created_at=now()+interval '1 second' WHERE job_id=?", used); // 같은 트랜잭션이라 시각이 같아 순서를 정해 둔다
        jdbc.update("INSERT INTO functional_menu_jobs(job_id,submission_id,member_id,crawl_job_id,document_digest,product_name,rules_version,status,generation_mode,snapshot,output) "
                + "VALUES (?,?,8602,?,'test','p','v','DRAFT','EXTERNAL','{}'::jsonb,'{}'::jsonb)", UUID.randomUUID(), submission, used);
        assertEquals("CRAWL_IN_USE", code(() -> remote.delete(submission, 8602, used)));
        assertTrue(remote.status(submission, 8602).path("job").path("inUse").asBoolean(), "가장 최근 수집이 쓰였다고 화면에 알린다");
        jdbc.update("INSERT INTO playwright_crawl_pages(job_id,page_index,url,title,body_text,elements,links,screenshot) VALUES (?,0,'u','t','b','[]','[]','\\x00'::bytea)", running);
        remote.delete(submission, 8602, running);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM playwright_crawl_jobs WHERE job_id=?", Integer.class, running));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM playwright_crawl_pages WHERE job_id=?", Integer.class, running), "저장 화면도 함께 지운다");
        assertEquals("CRAWL_NOT_FOUND", code(() -> remote.delete(submission, 8602, running)));
        assertThrows(RuntimeException.class, () -> remote.delete(submission, 8699, used), "다른 사용자의 수집은 지울 수 없다");
    }
}
