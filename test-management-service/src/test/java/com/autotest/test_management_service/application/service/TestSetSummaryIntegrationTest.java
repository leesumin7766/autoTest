package com.autotest.test_management_service.application.service;

import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 시험 세트 요약: 같은 지문 재사용, 문서·기준 변경 시 stale, 동시 시작 1건, 실패 기록, 소유권, 재기동 복구 */
@SpringBootTest(properties={"execution.worker.enabled=false","product-description.internal-token=test-token","s3.enabled=false","s3.access-key=test","s3.secret-key=test",
    "playwright.credentials-key-file=./build/test-playwright/credentials.key"})
@AutoConfigureMockMvc
class TestSetSummaryIntegrationTest {
    static final ObjectMapper mapper = new ObjectMapper();
    static final String BASE_FINGERPRINT = "test-set-summary-v1|criteria:fixture|model:claude-test|mode:mock";
    static volatile String fingerprint = BASE_FINGERPRINT;
    static volatile int summaryStatus = 200;
    static volatile String summaryError = "SUMMARY_FAILED";
    static volatile CountDownLatch gate;          // 설정되면 /summaries 가 이 래치를 기다린다
    static final List<String> summaryBodies = new CopyOnWriteArrayList<>();
    static final AtomicInteger summaryCalls = new AtomicInteger();
    static final ExecutorService threads = Executors.newCachedThreadPool();
    static final HttpServer processor;
    static {
        try {
            processor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            processor.setExecutor(threads);
            processor.createContext("/", exchange -> {
                byte[] request = exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getPath();
                assertEquals("test-token", exchange.getRequestHeaders().getFirst("X-Internal-Token"));
                int status = 200;
                String body;
                if (path.endsWith("/summaries/fingerprint")) {
                    body = "{\"fingerprint\":\"" + fingerprint + "\"}";
                } else {
                    summaryCalls.incrementAndGet();
                    summaryBodies.add(new String(request, StandardCharsets.UTF_8));
                    if (gate != null) {
                        try { gate.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    }
                    if (summaryStatus != 200) {
                        status = summaryStatus;
                        body = "{\"detail\":\"" + summaryError + "\"}";
                    } else {
                        body = "{\"summary\":{\"product\":null,\"documents\":[],\"environment\":[],\"features\":[],\"terminology\":[],"
                            + "\"scope\":{\"included\":[],\"excluded\":[]},\"crossDocumentDifferences\":[],\"requests\":[],\"uncertainties\":[],\"unverified\":[]},"
                            + "\"verification\":{\"quotes\":0,\"passed\":0,\"removed\":0,\"unverifiedItems\":0},"
                            + "\"usage\":{\"input\":3,\"cacheRead\":0,\"cacheWrite\":0,\"output\":2},\"model\":\"claude-test\",\"fingerprint\":\"" + fingerprint + "\"}";
                    }
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (java.io.IOException ignored) {
                } finally {
                    exchange.close();
                }
            });
            processor.start();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("MANUAL_REVIEW_SERVICE_URL", () -> "http://127.0.0.1:" + processor.getAddress().getPort());
        registry.add("spring.datasource.url", () -> {
            String url = System.getenv().getOrDefault("AUTOTEST_TEST_DATABASE_URL", "jdbc:postgresql://localhost:5432/autotest_test");
            if (!URI.create(url.substring(5)).getPath().endsWith("_test")) throw new IllegalStateException("An isolated *_test database is required");
            return url;
        });
    }
    @AfterAll static void stopServer() { processor.stop(0); threads.shutdownNow(); }

    @Autowired JdbcTemplate jdbc;
    @Autowired TestSetSummaryService service;
    @Autowired MockMvc mvc;
    @MockBean FileStoragePort storage;

    private final List<UUID> submissions = new ArrayList<>();

    @BeforeEach void reset() {
        fingerprint = BASE_FINGERPRINT;
        summaryStatus = 200;
        summaryError = "SUMMARY_FAILED";
        gate = null;
        summaryBodies.clear();
        summaryCalls.set(0);
    }

    @AfterEach void cleanup() {
        for (UUID submission : submissions) {
            jdbc.update("DELETE FROM test_set_summaries WHERE submission_id=?", submission);
            jdbc.update("DELETE FROM submission_files WHERE submission_id=?", submission);
            jdbc.update("DELETE FROM submissions WHERE submission_id=?", submission);
        }
        submissions.clear();
    }

    private UUID submission(long member) {
        var submission = UUID.randomUUID();
        submissions.add(submission);
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES(?,?,1,'PARSED',now())", submission, member);
        document(submission, "AGREEMENT", "PARSED", "시험 합의서 본문 AGREEMENT-MARKER");
        document(submission, "MANUAL", "PARSED", "매뉴얼 본문 MANUAL-MARKER");
        document(submission, "CONSULTATION", "FAILED", "SECRET-UNREADABLE-MARKER");
        return submission;
    }

    private UUID document(UUID submission, String role, String status, String text) {
        var file = UUID.randomUUID();
        jdbc.update("INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,mime_type,stored_path,extracted_text,status,uploaded_at) "
                + "VALUES(?,?,?,'PDF','PDF',?,'application/pdf','local:fixture',?,?,now())", file, submission, role, role + ".pdf", text, status);
        return file;
    }

    private JsonNode awaitSettled(UUID submission, long member) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        JsonNode latest;
        do {
            latest = service.get(submission, member).path("summary");
            if (!"RUNNING".equals(latest.path("status").asText())) return latest;
            Thread.sleep(30);
        } while (System.nanoTime() < deadline);
        return latest;
    }

    private String startedId(UUID submission, long member) {
        return service.start(submission, member).body().path("summaryId").asText();
    }

    @Test void startsOnceAndReusesTheCompletedSummaryForTheSameDigest() throws Exception {
        long member = 98401;
        var submission = submission(member);
        var first = service.start(submission, member);
        assertEquals(202, first.status().value());
        var done = awaitSettled(submission, member);
        assertEquals("COMPLETED", done.path("status").asText());
        assertEquals("claude-test", done.path("model").asText());
        assertTrue(done.path("output").path("documents").isArray());
        var again = service.start(submission, member);
        assertEquals(200, again.status().value());
        assertEquals(done.path("summaryId").asText(), again.body().path("summaryId").asText());
        assertEquals(1, summaryCalls.get());
        assertFalse(service.get(submission, member).path("stale").asBoolean(true));
    }

    @Test void everyRoleCountsSoAnAddedOrChangedDocumentMakesTheSummaryStale() throws Exception {
        long member = 98402;
        var submission = submission(member);
        service.start(submission, member);
        awaitSettled(submission, member);
        document(submission, "PRODUCT_DESCRIPTION", "PARSED", "제품설명서 PD-MARKER");
        assertTrue(service.get(submission, member).path("stale").asBoolean(false));
        assertEquals(202, service.start(submission, member).status().value());
        awaitSettled(submission, member);
        assertEquals(2, summaryCalls.get());
        assertFalse(service.get(submission, member).path("stale").asBoolean(true));
    }

    @Test void criteriaChangeMakesTheSummaryStaleWithoutAnyDocumentChange() throws Exception {
        long member = 98403;
        var submission = submission(member);
        service.start(submission, member);
        awaitSettled(submission, member);
        fingerprint = BASE_FINGERPRINT.replace("fixture", "changed");
        assertTrue(service.get(submission, member).path("stale").asBoolean(false));
        assertEquals(202, service.start(submission, member).status().value());
        assertEquals("COMPLETED", awaitSettled(submission, member).path("status").asText());
        assertEquals(2, summaryCalls.get());
    }

    @Test void concurrentStartsCreateOnlyOneRunningSummary() throws Exception {
        long member = 98404;
        var submission = submission(member);
        gate = new CountDownLatch(1);
        var start = new CountDownLatch(1);
        var calls = List.of(
                threads.submit(() -> { start.await(); return service.start(submission, member); }),
                threads.submit(() -> { start.await(); return service.start(submission, member); }));
        start.countDown();
        for (var call : calls) assertEquals(202, call.get(10, TimeUnit.SECONDS).status().value());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM test_set_summaries WHERE submission_id=? AND status='RUNNING'", Integer.class, submission));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (summaryCalls.get() < 1 && System.nanoTime() < deadline) Thread.sleep(10);
        gate.countDown();
        assertEquals("COMPLETED", awaitSettled(submission, member).path("status").asText());
        assertEquals(1, summaryCalls.get());
    }

    @Test void failureIsStoredWithTheServiceCodeOnly() throws Exception {
        long member = 98405;
        var submission = submission(member);
        summaryStatus = 413;
        summaryError = "INPUT_TOO_LARGE";
        startedId(submission, member);
        var failed = awaitSettled(submission, member);
        assertEquals("FAILED", failed.path("status").asText());
        assertEquals("INPUT_TOO_LARGE", failed.path("error").asText());
        assertTrue(failed.path("output").isMissingNode() || failed.path("output").isNull());
        assertEquals(1, summaryCalls.get());
    }

    @Test void unreadableDocumentIsSentWithoutItsTextAndEveryRoleIsListed() throws Exception {
        long member = 98406;
        var submission = submission(member);
        service.start(submission, member);
        awaitSettled(submission, member);
        String sent = summaryBodies.getFirst();
        assertFalse(sent.contains("SECRET-UNREADABLE-MARKER"));
        JsonNode documents = mapper.readTree(sent).path("documents");
        Map<String, JsonNode> byRole = new HashMap<>();
        for (JsonNode item : documents) byRole.put(item.path("role").asText(), item);
        assertEquals(Set.of("AGREEMENT", "MANUAL", "CONSULTATION"), byRole.keySet());
        assertEquals("PARSED", byRole.get("AGREEMENT").path("status").asText());
        assertTrue(byRole.get("AGREEMENT").path("text").asText().contains("AGREEMENT-MARKER"));
        assertEquals("UNREADABLE", byRole.get("CONSULTATION").path("status").asText());
        assertEquals("PARSE_FAILED", byRole.get("CONSULTATION").path("reason").asText());
        assertFalse(byRole.get("CONSULTATION").has("text"));
    }

    @Test void ownerIsRequiredAndNoReadableDocumentMeansNoCall() throws Exception {
        long member = 98407;
        var submission = submission(member);
        mvc.perform(get("/api/submissions/{id}/test-set-summary", submission).header("X-Member-Id", 98499))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/submissions/{id}/test-set-summary", submission).header("X-Member-Id", 98499))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/submissions/{id}/test-set-summary", submission).header("X-Member-Id", member))
                .andExpect(status().isOk());
        var empty = UUID.randomUUID();
        submissions.add(empty);
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES(?,?,1,'FAILED',now())", empty, member);
        document(empty, "MANUAL", "FAILED", "broken");
        mvc.perform(post("/api/submissions/{id}/test-set-summary", empty).header("X-Member-Id", member))
                .andExpect(status().isConflict());
        assertEquals(0, summaryCalls.get());
    }

    @Test void startupRecoveryClosesRunningRowsAsInterrupted() throws Exception {
        long member = 98408;
        var submission = submission(member);
        jdbc.update("INSERT INTO test_set_summaries(summary_id,submission_id,member_id,input_digest,status) VALUES(?,?,?,?,'RUNNING')",
                UUID.randomUUID(), submission, member, "a".repeat(64));
        service.recover();
        var row = jdbc.queryForMap("SELECT status,error,finished_at FROM test_set_summaries WHERE submission_id=?", submission);
        assertEquals("FAILED", row.get("status"));
        assertEquals("INTERRUPTED", row.get("error"));
        assertNotNull(row.get("finished_at"));
    }
}
