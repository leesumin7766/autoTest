package com.autotest.test_management_service.application.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmittedDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 시험별 제품 지식(01 자료 등록 직후). Jev 사전 점검을 통과해 AI 전달이 끝난 자료 묶음을 검토 서비스의 로컬 LLM이 읽어 정리하고,
 * 그 결과를 시험 작업(submission)과 자료 묶음 해시 단위로 저장한다. 자료가 바뀌면 다시 만든다.
 * 로컬 모델은 한 번에 하나만 답하므로 한 번에 한 작업만 돌린다. 문서 내용은 로그에 남기지 않는다.
 */
@Service
public class ProductKnowledgeService {
    private static final Logger log = LoggerFactory.getLogger(ProductKnowledgeService.class);
    static final int MAX_ATTEMPTS = 3;
    static final List<String> COUNTED = List.of("menus", "features", "navigation", "terms", "scope");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SubmissionPersistenceService submissions;
    private final String endpoint;
    private final String token;
    private final long timeoutSeconds;
    private final boolean enabled;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "product-knowledge");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile boolean recovered;

    public ProductKnowledgeService(JdbcTemplate jdbc, ObjectMapper mapper, SubmissionPersistenceService submissions,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}") String endpoint,
            @Value("${product-description.internal-token:}") String token,
            @Value("${product-knowledge.timeout-seconds:7200}") long timeoutSeconds,
            @Value("${product-knowledge.enabled:true}") boolean enabled) {
        this.jdbc = jdbc; this.mapper = mapper; this.submissions = submissions;
        this.endpoint = endpoint; this.token = token; this.timeoutSeconds = timeoutSeconds; this.enabled = enabled;
    }

    @jakarta.annotation.PreDestroy
    public void close() { worker.shutdownNow(); }

    private boolean configured() {
        try {
            URI uri = URI.create(endpoint);
            return !token.isBlank() && "http".equals(uri.getScheme()) && List.of("manual-review-service", "localhost", "127.0.0.1").contains(uri.getHost());
        } catch (Exception invalid) { return false; }
    }

    /** 자료 묶음이 준비된 작업을 하나 골라 뒤에서 만든다. 서버가 재시작되면 하던 작업은 처음부터 다시 한다. */
    @Scheduled(initialDelayString = "${product-knowledge.sweep-delay-ms:20000}", fixedDelayString = "${product-knowledge.sweep-delay-ms:20000}")
    public void sweep() {
        if (!enabled || !configured()) return;
        if (!recovered) {
            jdbc.update("UPDATE product_knowledge SET status='QUEUED', updated_at=now() WHERE status='RUNNING'");
            recovered = true;
        }
        if (!busy.compareAndSet(false, true)) return;
        try {
            var next = jdbc.query("""
                    SELECT d.submission_id, d.verified_document_digest FROM submission_ai_deliveries d
                    LEFT JOIN product_knowledge k ON k.submission_id = d.submission_id
                    WHERE d.status = 'DELIVERED' AND d.verified_document_digest IS NOT NULL
                      AND d.preflight_result->>'decision' IN ('READY', 'READY_WITH_WARNINGS')
                      AND (k.submission_id IS NULL OR k.document_digest <> d.verified_document_digest OR k.status = 'QUEUED'
                           OR (k.status = 'FAILED' AND k.attempts < ? AND k.updated_at < now() - interval '10 minutes'))
                    ORDER BY d.delivered_at DESC NULLS LAST LIMIT 1
                    """, (rs, n) -> new String[] {rs.getString(1), rs.getString(2)}, MAX_ATTEMPTS);
            if (next.isEmpty()) { busy.set(false); return; }
            UUID submission = UUID.fromString(next.getFirst()[0]);
            String digest = next.getFirst()[1];
            jdbc.update("""
                    INSERT INTO product_knowledge (submission_id, document_digest, status, attempts, started_at, updated_at)
                    VALUES (?, ?, 'RUNNING', 1, now(), now())
                    ON CONFLICT (submission_id) DO UPDATE SET status = 'RUNNING', error_code = NULL, started_at = now(), updated_at = now(),
                        attempts = CASE WHEN product_knowledge.document_digest = EXCLUDED.document_digest THEN product_knowledge.attempts + 1 ELSE 1 END,
                        document_digest = EXCLUDED.document_digest
                    """, submission, digest);
            worker.execute(() -> {
                try { run(submission, digest); }
                catch (RuntimeException failure) { finish(submission, digest, "PRODUCT_KNOWLEDGE_FAILED"); log.warn("product knowledge failed ({})", failure.getClass().getSimpleName()); }
                finally { busy.set(false); }
            });
        } catch (RuntimeException failure) {
            busy.set(false);
            throw failure;
        }
    }

    void run(UUID submission, String digest) {
        List<SubmittedDocument> documents = submissions.deliveryDocuments(submissions.findDocumentsBySubmissionId(SubmissionId.of(submission)));
        if (documents.isEmpty() || !digest.equals(DocumentDigest.of(documents))) {
            // 그사이 자료가 바뀌었다: 새 묶음이 다시 전달되면 그때 만든다.
            jdbc.update("UPDATE product_knowledge SET status='QUEUED', updated_at=now() WHERE submission_id=? AND document_digest=?", submission, digest);
            return;
        }
        var name = jdbc.query("SELECT name FROM submission_workspaces WHERE submission_id=?", (rs, n) -> rs.getString(1), submission);
        ObjectNode body = mapper.createObjectNode().put("product", name.isEmpty() ? "" : name.getFirst());
        var list = body.putArray("documents");
        for (SubmittedDocument document : documents) {
            if (document.extractedText() == null || document.extractedText().isBlank()) continue;
            list.addObject().put("role", document.role().name()).put("filename", document.originalFilename()).put("text", document.extractedText());
        }
        log.info("product knowledge started documents={}", list.size());
        try {
            var response = http.send(HttpRequest.newBuilder(URI.create(endpoint + "/product-knowledge")).header("X-Internal-Token", token)
                    .header("Content-Type", "application/json").timeout(Duration.ofSeconds(timeoutSeconds))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
            JsonNode answer = mapper.readTree(response.body());
            if (response.statusCode() != 200) {
                String code = answer.path("detail").asText("");
                finish(submission, digest, code.matches("[A-Z][A-Z0-9_]{2,59}") ? code : "PRODUCT_KNOWLEDGE_HTTP_" + response.statusCode());
                return;
            }
            JsonNode knowledge = answer.path("knowledge");
            String text = answer.path("text").asText("");
            if (!knowledge.isObject() || text.isBlank() || text.length() > 20_000) { finish(submission, digest, "PRODUCT_KNOWLEDGE_INVALID"); return; }
            ObjectNode stored = knowledge.deepCopy();
            for (String field : List.of("droppedUngrounded", "chunks", "chunkChars", "textTokensEstimate", "promptVersion"))
                if (answer.has(field)) stored.set(field, answer.get(field));
            if (answer.path("usage").isObject()) stored.set("usage", answer.get("usage"));
            String model = answer.path("model").asText("");
            jdbc.update("""
                    UPDATE product_knowledge SET status='READY', knowledge=?::jsonb, prefix_text=?, model=?, error_code=NULL, completed_at=now(), updated_at=now()
                    WHERE submission_id=? AND document_digest=? AND status='RUNNING'
                    """, mapper.writeValueAsString(stored), text, model.matches("[A-Za-z0-9:._/-]{1,80}") ? model : null, submission, digest);
            log.info("product knowledge ready");
        } catch (InterruptedException interrupted) {
            // 서버 종료로 끊김: 실패가 아니므로 시도 횟수를 되돌리고 다시 대기열에 넣는다.
            Thread.currentThread().interrupt();
            jdbc.update("UPDATE product_knowledge SET status='QUEUED', attempts=GREATEST(attempts-1,0), updated_at=now() WHERE submission_id=? AND document_digest=? AND status='RUNNING'",
                    submission, digest);
        } catch (Exception failure) {
            finish(submission, digest, "REVIEW_UNAVAILABLE");
        }
    }

    private void finish(UUID submission, String digest, String code) {
        jdbc.update("UPDATE product_knowledge SET status='FAILED', error_code=?, updated_at=now() WHERE submission_id=? AND document_digest=? AND status='RUNNING'",
                code, submission, digest);
    }

    private void owner(UUID submission, long member) {
        var rows = jdbc.query("SELECT member_id FROM submissions WHERE submission_id=?", (rs, n) -> rs.getLong(1), submission);
        if (rows.isEmpty()) throw new ProductDescriptionException(HttpStatus.NOT_FOUND, "SUBMISSION_NOT_FOUND", "문서 세트를 찾을 수 없습니다.");
        if (rows.getFirst() != member) throw new ProductDescriptionException(HttpStatus.FORBIDDEN, "FORBIDDEN", "이 문서 세트에 접근할 수 없습니다.");
    }

    /** 01 화면: 제품 지식 상태와 내용. 자료 묶음이 바뀌었는데 아직 새로 만들지 않았으면 OUTDATED. */
    public ObjectNode status(UUID submission, long member) {
        owner(submission, member);
        var out = mapper.createObjectNode();
        var delivery = jdbc.queryForList("SELECT status, verified_document_digest, preflight_result->>'decision' AS decision FROM submission_ai_deliveries WHERE submission_id=?", submission);
        boolean ready = !delivery.isEmpty() && "DELIVERED".equals(delivery.getFirst().get("status"))
                && List.of("READY", "READY_WITH_WARNINGS").contains(String.valueOf(delivery.getFirst().get("decision")));
        String digest = delivery.isEmpty() ? null : (String) delivery.getFirst().get("verified_document_digest");
        var rows = jdbc.queryForList("""
                SELECT status, document_digest, attempts, knowledge::text AS knowledge, prefix_text, model, error_code, started_at, completed_at
                FROM product_knowledge WHERE submission_id=?
                """, submission);
        if (rows.isEmpty()) return out.put("status", ready ? "QUEUED" : "WAITING_DOCUMENTS").put("enabled", enabled && configured());
        var row = rows.getFirst();
        String status = String.valueOf(row.get("status"));
        if (digest != null && !digest.equals(row.get("document_digest"))) status = "OUTDATED";
        out.put("status", status).put("enabled", enabled && configured()).put("attempts", ((Number) row.get("attempts")).intValue())
                .put("maxAttempts", MAX_ATTEMPTS);
        if (row.get("model") != null) out.put("model", String.valueOf(row.get("model")));
        if (row.get("error_code") != null) out.put("errorCode", String.valueOf(row.get("error_code")));
        if (row.get("started_at") != null) out.put("startedAt", instant(row.get("started_at")));
        if (row.get("completed_at") != null) out.put("completedAt", instant(row.get("completed_at")));
        if (row.get("knowledge") != null) {
            try {
                JsonNode knowledge = mapper.readTree(String.valueOf(row.get("knowledge")));
                var counts = out.putObject("counts");
                for (String field : COUNTED) counts.put(field, knowledge.path(field).size());
                out.set("knowledge", knowledge);
                out.put("text", String.valueOf(row.get("prefix_text")));
            } catch (Exception unreadable) { out.put("status", "FAILED").put("errorCode", "PRODUCT_KNOWLEDGE_INVALID"); }
        }
        return out;
    }

    private static String instant(Object value) {
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant().toString();
        if (value instanceof java.time.OffsetDateTime time) return time.toInstant().toString();
        return value.toString();
    }

    /** 사용자가 다시 만들기를 누름: 실패 횟수를 지우고 대기열에 넣는다. */
    public ObjectNode regenerate(UUID submission, long member) {
        owner(submission, member);
        int changed = jdbc.update("UPDATE product_knowledge SET status='QUEUED', attempts=0, error_code=NULL, updated_at=now() WHERE submission_id=? AND status <> 'RUNNING'", submission);
        if (changed == 0 && !jdbc.queryForList("SELECT 1 FROM product_knowledge WHERE submission_id=? AND status='RUNNING'", submission).isEmpty())
            throw new ProductDescriptionException(HttpStatus.CONFLICT, "PRODUCT_KNOWLEDGE_RUNNING", "제품 지식을 만드는 중입니다.");
        return status(submission, member);
    }

    /** 02·06 이 입력 맨 앞에 붙일 고정 텍스트. 지금 자료 묶음으로 만든 것이 준비됐을 때만. */
    public Optional<String> prefixText(UUID submission) {
        var rows = jdbc.query("""
                SELECT k.prefix_text FROM product_knowledge k JOIN submission_ai_deliveries d ON d.submission_id = k.submission_id
                WHERE k.submission_id=? AND k.status='READY' AND k.document_digest = d.verified_document_digest
                """, (rs, n) -> rs.getString(1), submission);
        return rows.isEmpty() || rows.getFirst() == null ? Optional.empty() : Optional.of(rows.getFirst());
    }
}
