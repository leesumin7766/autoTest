package com.autotest.test_management_service.application.service;

import com.autotest.common_lib.exception.*;
import com.autotest.test_management_service.domain.submission.*;
import com.autotest.test_management_service.exception.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 시험 세트 요약(4단계). 제출의 모든 역할 문서를 검토 서비스가 한 번 읽어 요약을 만들고 저장한다.
 * 호출은 사용자가 버튼을 눌렀을 때만 시작하며, 같은 입력 지문의 완료 요약은 다시 만들지 않는다.
 */
@Service
public class TestSetSummaryService {
    private static final Logger logger = LoggerFactory.getLogger(TestSetSummaryService.class);
    /** 요약 호출 시간 상한. 검토 서비스는 긴 출력을 스트리밍으로 받는다 */
    static final Duration CALL_LIMIT = Duration.ofMinutes(15);
    private static final int MAX_RESULT_BYTES = 10 * 1024 * 1024;
    private static final Pattern CODE = Pattern.compile("^[A-Z][A-Z0-9_]{0,79}$");
    private static final String SELECT = "SELECT summary_id,status,model,error,output::text AS output,usage::text AS usage,created_at,finished_at,input_digest FROM test_set_summaries";
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SubmissionRepository submissions;
    private final SubmissionPersistenceService persistence;
    private final TransactionTemplate tx;
    private final String endpoint, token;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();

    public record Started(HttpStatus status, ObjectNode body) {}
    private record Latest(ObjectNode row, String digest) {}
    private record Claim(Started started, boolean created) {}
    private static class ProcessingFailure extends RuntimeException {
        final String code;
        ProcessingFailure(String code) { this.code = code; }
    }

    public TestSetSummaryService(JdbcTemplate jdbc, ObjectMapper mapper, SubmissionRepository submissions,
            SubmissionPersistenceService persistence, PlatformTransactionManager manager,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}") String endpoint,
            @Value("${product-description.internal-token:}") String token) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.submissions = submissions;
        this.persistence = persistence;
        this.tx = new TransactionTemplate(manager);
        this.endpoint = endpoint;
        this.token = token;
    }

    @jakarta.annotation.PreDestroy public void close() { worker.shutdownNow(); }

    /** 서버가 요약 호출 도중 꺼졌다면 그 행은 끝나지 않는다. 다음 기동 때 중단으로 닫는다 */
    @EventListener(ApplicationReadyEvent.class) public void recover() {
        jdbc.update("UPDATE test_set_summaries SET status='FAILED', error='INTERRUPTED', finished_at=now() WHERE status='RUNNING'");
    }

    private void owner(UUID id, long member) {
        var submission = submissions.findById(SubmissionId.of(id)).orElseThrow(() -> new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
        if (submission.memberId().value() != member) throw new CommonException(CommonErrorCode.ACCESS_DENIED);
    }

    static boolean readable(SubmittedDocument document) {
        return document.status() == SubmissionStatus.PARSED && document.extractedText() != null && !document.extractedText().isBlank();
    }

    /** 검토 서비스에 보내지 않는 문서는 이유 코드만 가진다. 본문은 보내지도, 지문에 넣지도 않는다 */
    static String reason(SubmittedDocument document) {
        if (readable(document)) return null;
        return switch (document.status()) {
            case PARSED -> "EMPTY_TEXT";
            case FAILED -> "PARSE_FAILED";
            default -> "NOT_PARSED";
        };
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 입력 지문. 제출의 모든 역할 문서(역할·fileId·본문 SHA-256, 역할 이름 순)를 SHA-256 한 값에 검토 서비스의
     * 기준 지문(기준 파일 SHA·프롬프트 버전 등)을 더해 다시 SHA-256 한다. 읽지 못한 문서는 본문 해시 자리에 UNREADABLE 을 넣는다.
     */
    static String digest(List<SubmittedDocument> documents, String fingerprint) {
        String lines = documents.stream()
                .sorted(Comparator.comparing(document -> document.role().name()))
                .map(document -> document.role().name() + "|" + document.fileId() + "|"
                        + (readable(document) ? sha256(document.extractedText()) : "UNREADABLE"))
                .reduce((left, right) -> left + "\n" + right).orElse("");
        return sha256(sha256(lines) + "|" + fingerprint);
    }

    /** 검토 서비스의 기준 지문. 얻지 못하면 null (시작은 막고, 조회는 최신성을 모름으로 표시한다) */
    private String fingerprint() {
        try {
            var response = http.send(HttpRequest.newBuilder(URI.create(endpoint + "/summaries/fingerprint"))
                    .header("X-Internal-Token", token).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                String value = mapper.readTree(response.body()).path("fingerprint").asText("");
                if (!value.isBlank() && value.length() <= 200) return value;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 연결 실패 상세는 응답·로그에 남기지 않는다
        }
        return null;
    }

    private void requireConfigured() {
        URI uri = URI.create(endpoint);
        if (token.isBlank() || !"http".equals(uri.getScheme())
                || !Set.of("manual-review-service", "localhost", "127.0.0.1").contains(uri.getHost())) {
            throw new TestManagementException(TestManagementErrorCode.TEST_SET_SUMMARY_UNAVAILABLE);
        }
    }

    private ObjectNode row(ResultSet rs) throws SQLException {
        var value = mapper.createObjectNode().put("summaryId", rs.getString("summary_id")).put("status", rs.getString("status"))
                .put("model", rs.getString("model")).put("error", rs.getString("error"))
                .put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
        if (rs.getTimestamp("finished_at") != null) value.put("finishedAt", rs.getTimestamp("finished_at").toInstant().toString());
        if (rs.getString("output") != null) value.set("output", parse(rs.getString("output")));
        if (rs.getString("usage") != null) value.set("usage", parse(rs.getString("usage")));
        return value;
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new ProcessingFailure("INVALID_SUMMARY_RESULT");
        }
    }

    public ObjectNode get(UUID id, long member) {
        owner(id, member);
        var documents = persistence.findDocumentsBySubmissionId(SubmissionId.of(id));
        var view = mapper.createObjectNode();
        view.put("eligible", documents.stream().anyMatch(TestSetSummaryService::readable));
        Boolean running = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM test_set_summaries WHERE submission_id=? AND status='RUNNING')", Boolean.class, id);
        view.put("running", Boolean.TRUE.equals(running));
        var latest = jdbc.query(SELECT + " WHERE submission_id=? ORDER BY created_at DESC LIMIT 1", (rs, n) -> new Latest(row(rs), rs.getString("input_digest")), id);
        if (latest.isEmpty()) {
            view.putNull("summary");
            view.putNull("stale");
            return view;
        }
        view.set("summary", latest.getFirst().row());
        // 최신 요약의 지문과 지금 문서 기준 지문을 비교한다. 검토 서비스에 닿지 않으면 알 수 없음(null)
        String fingerprint = fingerprint();
        view.put("stale", fingerprint == null ? null : !digest(documents, fingerprint).equals(latest.getFirst().digest()));
        return view;
    }

    /** 이 제출의 최신 요약이 완료 상태이고 지금 문서 지문과 같을 때만 그 요약(출력)을 돌려준다. 아니면 비어 있다 */
    public record Fresh(UUID summaryId, JsonNode output) {}
    public Optional<Fresh> fresh(UUID id) {
        var latest = jdbc.query(SELECT + " WHERE submission_id=? ORDER BY created_at DESC LIMIT 1", (rs, n) -> new Latest(row(rs), rs.getString("input_digest")), id);
        if (latest.isEmpty() || !"COMPLETED".equals(latest.getFirst().row().path("status").asText())) return Optional.empty();
        String fingerprint = fingerprint();
        if (fingerprint == null) return Optional.empty();
        var documents = persistence.findDocumentsBySubmissionId(SubmissionId.of(id));
        if (!digest(documents, fingerprint).equals(latest.getFirst().digest())) return Optional.empty();
        return Optional.of(new Fresh(UUID.fromString(latest.getFirst().row().path("summaryId").asText()), latest.getFirst().row().path("output")));
    }

    /** 같은 지문의 완료 요약이 있으면 200으로 그것을 돌려준다. 진행 중 요약이 있으면 그것을, 없으면 새로 시작하고 202를 준다 */
    public Started start(UUID id, long member) {
        owner(id, member);
        requireConfigured();
        var documents = persistence.findDocumentsBySubmissionId(SubmissionId.of(id));
        if (documents.stream().noneMatch(TestSetSummaryService::readable)) {
            throw new TestManagementException(TestManagementErrorCode.TEST_SET_SUMMARY_DOCUMENT_REQUIRED);
        }
        String fingerprint = fingerprint();
        if (fingerprint == null) throw new TestManagementException(TestManagementErrorCode.TEST_SET_SUMMARY_UNAVAILABLE);
        String digest = digest(documents, fingerprint);
        UUID summary = UUID.randomUUID();
        // 제출 행을 잠가 같은 제출의 동시 요청이 한 번에 하나만 RUNNING 을 만들게 한다(부분 유니크 인덱스가 마지막 방어)
        Claim claim = tx.execute(status -> {
            submissions.findByIdForUpdate(SubmissionId.of(id)).orElseThrow(() -> new CommonException(CommonErrorCode.RESOURCE_NOT_FOUND));
            var done = jdbc.query(SELECT + " WHERE submission_id=? AND input_digest=? AND status='COMPLETED' ORDER BY finished_at DESC LIMIT 1",
                    (rs, n) -> row(rs), id, digest);
            if (!done.isEmpty()) return new Claim(new Started(HttpStatus.OK, done.getFirst()), false);
            var running = jdbc.query(SELECT + " WHERE submission_id=? AND status='RUNNING' LIMIT 1", (rs, n) -> row(rs), id);
            if (!running.isEmpty()) return new Claim(new Started(HttpStatus.ACCEPTED, running.getFirst()), false);
            jdbc.update("INSERT INTO test_set_summaries(summary_id,submission_id,member_id,input_digest,status) VALUES(?,?,?,?,'RUNNING')",
                    summary, id, member, digest);
            return new Claim(new Started(HttpStatus.ACCEPTED, jdbc.query(SELECT + " WHERE summary_id=?", (rs, n) -> row(rs), summary).getFirst()), true);
        });
        if (claim.created()) {
            List<SubmittedDocument> snapshot = List.copyOf(documents);
            Runnable launch = () -> worker.submit(() -> run(summary, snapshot, fingerprint));
            // 매뉴얼 검토 시작처럼 바깥 트랜잭션 안에서 불렸다면, 행이 커밋된 뒤에 실행해야 결과를 기록할 수 있다
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { launch.run(); }
                });
            } else {
                launch.run();
            }
        }
        return claim.started();
    }

    private ObjectNode request(List<SubmittedDocument> documents) {
        var body = mapper.createObjectNode();
        var items = body.putArray("documents");
        documents.stream().sorted(Comparator.comparing(document -> document.role().name())).forEach(document -> {
            String filename = document.originalFilename() == null || document.originalFilename().isBlank()
                    ? document.role().name() : document.originalFilename();
            filename = filename.length() > 255 ? filename.substring(0, 255) : filename;
            var item = items.addObject().put("role", document.role().name()).put("filename", filename);
            if (readable(document)) item.put("status", "PARSED").put("text", document.extractedText());
            else item.put("status", "UNREADABLE").put("reason", reason(document));
        });
        return body;
    }

    /** 검토 서비스 응답 오류의 detail 코드만 저장한다. 본문은 저장하지 않는다 */
    private String errorCode(String body) {
        try {
            String code = mapper.readTree(body).path("detail").asText("");
            if (CODE.matcher(code).matches()) return code;
        } catch (Exception ignored) {
            // 코드가 없는 응답은 기본 코드로 본다
        }
        return "SUMMARY_FAILED";
    }

    /** 연결 실패·시간 초과는 구분하고, 그 밖의 실패(저장 포함)는 일반 코드로 둔다. 예외 메시지는 저장하지 않는다 */
    static String failureCode(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.net.http.HttpTimeoutException) return "TIMEOUT";
        }
        return ManualReviewService.unreachable(error) ? "SERVICE_UNAVAILABLE" : "SUMMARY_FAILED";
    }

    private void run(UUID summary, List<SubmittedDocument> documents, String fingerprint) {
        String code = null;
        try {
            var body = request(documents).toString();
            var httpRequest = HttpRequest.newBuilder(URI.create(endpoint + "/summaries")).header("X-Internal-Token", token)
                    .header("Content-Type", "application/json").timeout(CALL_LIMIT)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var future = http.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> response;
            try {
                response = future.get(CALL_LIMIT.toSeconds(), TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new ProcessingFailure("TIMEOUT");
            }
            if (response.statusCode() != 200) throw new ProcessingFailure(errorCode(response.body()));
            if (response.body().getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES) throw new ProcessingFailure("RESULT_TOO_LARGE");
            JsonNode value = parse(response.body());
            if (!fingerprint.equals(value.path("fingerprint").asText())) throw new ProcessingFailure("FINGERPRINT_CHANGED");
            if (!value.path("summary").isObject()) throw new ProcessingFailure("INVALID_SUMMARY_RESULT");
            // 근거 검증 통계는 요약 결과와 함께 저장한다(화면이 제거된 인용 수를 보여 준다)
            ObjectNode output = ((ObjectNode) value.path("summary")).deepCopy();
            output.set("verification", value.path("verification").isObject() ? value.path("verification") : mapper.createObjectNode());
            String usage = value.path("usage").isObject() ? value.path("usage").toString() : "{}";
            jdbc.update("""
                UPDATE test_set_summaries SET status='COMPLETED',output=?::jsonb,usage=?::jsonb,model=?,fingerprint=?,finished_at=now()
                WHERE summary_id=? AND status='RUNNING'
                """, output.toString(), usage, value.path("model").asText(null), fingerprint, summary);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            code = "INTERRUPTED";
        } catch (ProcessingFailure e) {
            code = e.code;
        } catch (Exception e) {
            code = failureCode(e);
        }
        if (code != null) {
            jdbc.update("UPDATE test_set_summaries SET status='FAILED',error=?,finished_at=now() WHERE summary_id=? AND status='RUNNING'", code, summary);
            logger.warn("Test set summary failed: summary={} code={}", summary, code);
        }
    }
}
