package com.autotest.test_management_service.application.crawler;

import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.autotest.test_management_service.application.productdescription.ProductDescriptionJobRepository;
import com.autotest.test_management_service.application.service.DocumentDigest;
import com.autotest.test_management_service.application.service.SubmissionPersistenceService;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionRepository;
import com.autotest.test_management_service.domain.submission.SubmissionStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class PlaywrightSetupService {
    /** 비밀값이 있는 로그인 방식. SSO 는 세션 로그인(요청 헤더·브라우저 세션)이다 */
    static final Set<String> SECRET_METHODS = Set.of("FORM_AUTO", "BASIC_AUTH", "SSO");
    private static final String SESSION_REQUIRED = "세션 정보(요청 헤더·쿠키)를 넣거나, 원격 PC에서 직접 로그인해 세션을 받아 주세요.";
    private static final Set<String> LOGIN_METHODS = Set.of("NONE", "FORM_AUTO", "BASIC_AUTH", "MANUAL", "SSO", "OTHER");
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|token|cookie|secret|authorization|api[-_ ]?key)\\b\\s*[:=]\\s*\\S+");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SubmissionPersistenceService submissions;
    private final SubmissionRepository repository;
    private final ProductDescriptionJobRepository verdicts;
    private final TransactionTemplate transactions;
    private final PlaywrightCredentialCipher credentialCipher;

    public PlaywrightSetupService(JdbcTemplate jdbc, ObjectMapper mapper,
            SubmissionPersistenceService submissions, SubmissionRepository repository,
            ProductDescriptionJobRepository verdicts, PlatformTransactionManager transactionManager,
            PlaywrightCredentialCipher credentialCipher) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.submissions = submissions;
        this.repository = repository;
        this.verdicts = verdicts;
        this.transactions = new TransactionTemplate(transactionManager);
        this.credentialCipher = credentialCipher;
    }

    private ProductDescriptionException error(HttpStatus status, String code, String message) {
        return new ProductDescriptionException(status, code, message);
    }

    private record Verified(String digest) { }

    String verifiedDigest(UUID id,long memberId) { return verifyReadySubmission(id,memberId).digest(); }

    public record Prepared(SetupView setup,String passwordCiphertext,boolean captureSession) {
        @Override public String toString() { return "PreparedBrowserCheck[redacted]"; }
    }
    Prepared prepareCheck(UUID id,long member,SetupRequest request,boolean connectionOnly) {
        verifyReadySubmission(id,member);
        if(request==null) throw error(HttpStatus.BAD_REQUEST,"PLAYWRIGHT_SETUP_INVALID","URL을 입력해 주세요.");
        CrawlAutomation automation=request.automation()==null?CrawlAutomation.defaults():request.automation().normalized();
        if(connectionOnly) {
            automation=new CrawlAutomation("","","","","","","","",automation.allowedOrigins(),
                    java.util.List.of(),java.util.List.of(),1,1,30,1440,900,automation.pageLoadTimeoutSeconds(),automation.ignoreHTTPSErrors());
            request=new SetupRequest(request.targetUrl(),"NONE","","","","",request.testEnvironmentConfirmed(),automation,null,false);
        }
        validate(request); automation.validate(request.targetUrl().trim(),request.loginMethod());
        String secret=null;boolean capture=false;
        if(SECRET_METHODS.contains(request.loginMethod())) {
            boolean session="SSO".equals(request.loginMethod());
            if(session && SessionSecret.captureRequest(mapper,request.password())) capture=true;
            else if(request.password()!=null && !request.password().isEmpty())
                secret=credentialCipher.encrypt(id,session?SessionSecret.normalize(mapper,request.password()):request.password());
            else {
                var old=jdbc.query("SELECT target_url,login_method,automation_config::text,password_ciphertext FROM playwright_crawl_setups WHERE submission_id=? AND member_id=?",
                        (rs,n)->new SavedLogin(rs.getString(1),rs.getString(2),readAutomation(rs.getString(3)),rs.getString(4)),id,member)
                        .stream().findFirst().orElse(null);
                if(old!=null && old.method().equals(request.loginMethod()) && old.automation().username().equals(automation.username())
                        && CrawlAutomation.origin(old.target()).equals(CrawlAutomation.origin(request.targetUrl().trim()))
                        && loginOrigin(old.target(),old.automation()).equals(loginOrigin(request.targetUrl().trim(),automation))) secret=old.ciphertext();
                if(secret==null && session) secret=capturedSession(id,member,request.targetUrl().trim());
            }
            if(secret==null && !capture) throw error(HttpStatus.BAD_REQUEST,"PLAYWRIGHT_PASSWORD_REQUIRED",session?SESSION_REQUIRED:"로그인 비밀번호를 입력해 주세요.");
        }
        return new Prepared(new SetupView(request.targetUrl().trim(),request.loginMethod(),clean(request.loginInstructions()),
                clean(request.testAccountLabel()),clean(request.crawlScopeNotes()),clean(request.testDataNotes()),
                request.testEnvironmentConfirmed(),false,"DRAFT",automation,secret!=null),secret,capture);
    }

    private Verified verifyReadySubmission(UUID id, long memberId) {
        var submission = submissions.findById(SubmissionId.of(id))
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "SUBMISSION_NOT_FOUND", "문서 세트를 찾을 수 없습니다."));
        if (submission.memberId().value() != memberId)
            throw error(HttpStatus.FORBIDDEN, "FORBIDDEN", "이 문서 세트에 접근할 수 없습니다.");
        var docs = submissions.deliveryDocuments(submissions.findDocumentsBySubmissionId(SubmissionId.of(id)));
        var roles = docs.stream().map(d -> d.role()).collect(java.util.stream.Collectors.toSet());
        if (docs.size() < 2 || docs.size() > 3 || roles.size() != docs.size()
                || !roles.containsAll(Set.of(
                        com.autotest.test_management_service.domain.submission.SubmissionType.FUNCTION_LIST,
                        com.autotest.test_management_service.domain.submission.SubmissionType.MANUAL))
                || docs.stream().anyMatch(d -> d.status() != SubmissionStatus.PARSED
                        || d.extractedText() == null || d.extractedText().isBlank()))
            throw error(HttpStatus.CONFLICT, "DOCUMENTS_NOT_READY", "기능리스트와 매뉴얼이 정상 파싱되어야 합니다.");
        var verdict = verdicts.findDeliveryVerdict(id).orElse(null);
        if (verdict == null || !"DELIVERED".equals(verdict.status()))
            throw error(HttpStatus.CONFLICT, "PREFLIGHT_NOT_VERIFIED", "Jev 사전 검증 완료 후 준비 설정을 저장할 수 있습니다.");
        try {
            var preflight = mapper.readTree(verdict.preflightJson() == null ? "{}" : verdict.preflightJson());
            if (!Set.of("READY", "READY_WITH_WARNINGS").contains(preflight.path("decision").asText())
                    || (preflight.path("generationGate").has("allowed")
                            && !preflight.path("generationGate").path("allowed").asBoolean()))
                throw error(HttpStatus.CONFLICT, "PREFLIGHT_BLOCKED", "Jev 사전 검증이 차단되어 Playwright 준비를 진행할 수 없습니다.");
            String currentDigest = DocumentDigest.of(docs);
            if (!currentDigest.equals(verdict.documentDigest()))
                throw error(HttpStatus.CONFLICT, "DOCUMENT_VERSION_MISMATCH", "문서가 변경되어 Jev 사전 검증을 다시 해야 합니다.");
            return new Verified(currentDigest);
        } catch (ProductDescriptionException known) {
            throw known;
        } catch (Exception failure) {
            throw error(HttpStatus.CONFLICT, "PREFLIGHT_NOT_VERIFIED", "Jev 검증 기록을 확인할 수 없습니다.");
        }
    }

    public boolean trustedTargetCertificate(UUID id,long memberId,String targetUrl) {
        var submission=repository.findById(SubmissionId.of(id)).orElseThrow(()->error(HttpStatus.NOT_FOUND,"SUBMISSION_NOT_FOUND","문서 세트를 찾을 수 없습니다."));
        if(submission.memberId().value()!=memberId)throw error(HttpStatus.FORBIDDEN,"FORBIDDEN","이 문서 세트에 접근할 수 없습니다.");
        String origin=CrawlAutomation.origin(targetUrl);
        var current=get(id,memberId);
        if(current!=null&&origin.equals(CrawlAutomation.origin(current.targetUrl())))return Boolean.TRUE.equals(current.automation().ignoreHTTPSErrors());
        return jdbc.query("SELECT setup_snapshot->>'targetUrl' FROM playwright_crawl_jobs WHERE member_id=? AND status='COMPLETED' AND setup_snapshot->'automation'->>'ignoreHTTPSErrors'='true' ORDER BY created_at DESC LIMIT 500",
                (rs,n)->rs.getString(1),memberId).stream().anyMatch(url->{try{return origin.equals(CrawlAutomation.origin(url));}catch(Exception invalid){return false;}});
    }

    public String configurationVersion(UUID id,long member){
        return jdbc.query("SELECT updated_at::text FROM playwright_crawl_setups WHERE submission_id=? AND member_id=?",(rs,n)->rs.getString(1),id,member).stream().findFirst().orElse("");
    }

    /**
     * 로그인 설정 조회. 로그인 정보는 문서와 따로 기억하므로 문서가 바뀌어도 stale 로 보지 않는다(항상 false).
     * document_digest 는 저장만 하고 판단에는 쓰지 않는다. 문서 준비 상태 확인(verifyReadySubmission)은 그대로 한다.
     */
    public SetupView get(UUID id, long memberId) {
        verifyReadySubmission(id, memberId);
        var rows = jdbc.query("""
                SELECT target_url, login_method, login_instructions, test_account_label,
                       crawl_scope_notes, test_data_notes, test_environment_confirmed,
                       automation_config::text, password_ciphertext IS NOT NULL AS password_configured
                FROM playwright_crawl_setups WHERE submission_id=? AND member_id=?
                """, (rs, row) -> new SetupView(rs.getString("target_url"), rs.getString("login_method"),
                        rs.getString("login_instructions"), rs.getString("test_account_label"),
                        rs.getString("crawl_scope_notes"), rs.getString("test_data_notes"),
                        rs.getBoolean("test_environment_confirmed"),
                        false,
                        "CONFIGURED", readAutomation(rs.getString("automation_config")),
                        rs.getBoolean("password_configured")), id, memberId);
        return rows.stream().findFirst().orElse(null);
    }

    public SetupView save(UUID id, long memberId, SetupRequest request) {
        validate(request);
        CrawlAutomation automation = request.automation() == null
                ? CrawlAutomation.defaults() : request.automation().normalized();
        automation.validate(request.targetUrl().trim(), request.loginMethod());
        Verified initial = verifyReadySubmission(id, memberId);
        transactions.execute(tx -> {
            repository.findByIdForUpdate(SubmissionId.of(id))
                    .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "SUBMISSION_NOT_FOUND", "문서 세트를 찾을 수 없습니다."));
            Verified current = verifyReadySubmission(id, memberId);
            if (!initial.digest().equals(current.digest()))
                throw error(HttpStatus.CONFLICT, "DOCUMENT_VERSION_MISMATCH", "준비 설정을 저장하는 동안 문서가 변경되었습니다.");
            var previous = jdbc.query("""
                    SELECT target_url, login_method, automation_config::text, password_ciphertext
                    FROM playwright_crawl_setups WHERE submission_id=? AND member_id=?
                    """, (rs, row) -> new SavedLogin(rs.getString("target_url"), rs.getString("login_method"),
                            readAutomation(rs.getString("automation_config")), rs.getString("password_ciphertext")), id, memberId)
                    .stream().findFirst().orElse(null);
            String password = request.password();
            String ciphertext = null;
            boolean automatic = SECRET_METHODS.contains(request.loginMethod());
            boolean session = "SSO".equals(request.loginMethod());
            if (session && SessionSecret.captureRequest(mapper, password)) password = null;
            if (automatic && !request.clearPassword()) {
                if (password != null && !password.isEmpty()) {
                    ciphertext = credentialCipher.encrypt(id, session ? SessionSecret.normalize(mapper, password) : password);
                } else if (previous != null && previous.ciphertext() != null
                        && previous.method().equals(request.loginMethod())
                        && previous.automation().username().equals(automation.username())
                        && CrawlAutomation.origin(previous.target()).equals(CrawlAutomation.origin(request.targetUrl().trim()))
                        && loginOrigin(previous.target(), previous.automation()).equals(loginOrigin(request.targetUrl().trim(), automation))) {
                    ciphertext = previous.ciphertext();
                } else if (session && (ciphertext = capturedSession(id, memberId, request.targetUrl().trim())) != null) {
                    // 원격 PC에서 직접 로그인해 받은 세션을 설정에 붙인다
                } else {
                    throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_PASSWORD_REQUIRED", session ? SESSION_REQUIRED
                            : "자동 로그인 비밀번호를 입력해 주세요. 계정이나 로그인 사이트를 바꾸면 다시 입력해야 합니다.");
                }
            }
            if (automatic && ciphertext == null)
                throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_PASSWORD_REQUIRED",
                        "비밀번호를 삭제하려면 로그인 방식을 변경해 주세요.");
            jdbc.update("""
                    INSERT INTO playwright_crawl_setups(
                        submission_id, member_id, target_url, login_method, login_instructions,
                        test_account_label, crawl_scope_notes, test_data_notes,
                        test_environment_confirmed, document_digest, automation_config, password_ciphertext, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, now())
                    ON CONFLICT (submission_id) DO UPDATE SET
                        member_id=EXCLUDED.member_id, target_url=EXCLUDED.target_url,
                        login_method=EXCLUDED.login_method, login_instructions=EXCLUDED.login_instructions,
                        test_account_label=EXCLUDED.test_account_label, crawl_scope_notes=EXCLUDED.crawl_scope_notes,
                        test_data_notes=EXCLUDED.test_data_notes,
                        test_environment_confirmed=EXCLUDED.test_environment_confirmed,
                        document_digest=EXCLUDED.document_digest, automation_config=EXCLUDED.automation_config,
                        password_ciphertext=EXCLUDED.password_ciphertext, updated_at=now()
                    """, id, memberId, request.targetUrl().trim(), request.loginMethod(),
                    clean(request.loginInstructions()), clean(request.testAccountLabel()),
                    clean(request.crawlScopeNotes()), clean(request.testDataNotes()),
                    request.testEnvironmentConfirmed(), current.digest(), writeAutomation(automation), ciphertext);
            return null;
        });
        return get(id, memberId);
    }

    private String clean(String value) { return value == null ? "" : value.trim(); }

    /** 원격 PC에서 직접 로그인해 받은 가장 최근 세션(암호문). 같은 사이트의 것만 */
    String capturedSession(UUID id, long member, String target) {
        String origin = CrawlAutomation.origin(target);
        return jdbc.query("SELECT setup_snapshot->>'targetUrl', password_ciphertext FROM playwright_crawl_jobs"
                + " WHERE submission_id=? AND member_id=? AND purpose='LOGIN' AND status='COMPLETED'"
                + " AND check_result->>'sessionCaptured'='true' AND password_ciphertext IS NOT NULL ORDER BY updated_at DESC LIMIT 5",
                (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, id, member).stream()
                .filter(row -> { try { return origin.equals(CrawlAutomation.origin(row[0])); } catch (Exception other) { return false; } })
                .map(row -> row[1]).findFirst().orElse(null);
    }

    private record SavedLogin(String target, String method, CrawlAutomation automation, String ciphertext) { }

    private String loginOrigin(String target, CrawlAutomation automation) {
        return CrawlAutomation.origin(automation.loginUrl().isBlank() ? target : automation.loginUrl());
    }

    private CrawlAutomation readAutomation(String json) {
        if (json == null || "{}".equals(json)) return CrawlAutomation.defaults();
        try { return mapper.readValue(json, CrawlAutomation.class).normalized(); }
        catch (Exception invalid) {
            throw error(HttpStatus.INTERNAL_SERVER_ERROR, "PLAYWRIGHT_CONFIG_INVALID", "저장된 자동화 설정을 읽을 수 없습니다.");
        }
    }

    private String writeAutomation(CrawlAutomation config) {
        try { return mapper.writeValueAsString(config); }
        catch (Exception invalid) { throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_AUTOMATION_INVALID", "자동화 설정을 확인해 주세요."); }
    }

    private void validate(SetupRequest request) {
        if (request == null || request.targetUrl() == null || request.loginMethod() == null)
            throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_SETUP_INVALID", "접속 URL과 로그인 방식을 입력해 주세요.");
        String url = request.targetUrl().trim();
        try {
            CrawlAutomation.webUrl(url);
        } catch (IllegalArgumentException invalid) {
            throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_URL_INVALID",
                    "http 또는 https URL을 입력하세요. URL에 계정정보(아이디:비밀번호@)는 넣지 마세요.");
        }
        if (!LOGIN_METHODS.contains(request.loginMethod()))
            throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_LOGIN_METHOD_INVALID", "로그인 방식을 선택해 주세요.");
        if (request.password() != null && request.password().length() > ("SSO".equals(request.loginMethod()) ? SessionSecret.MAX_CHARS : 4096))
            throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_SETUP_TOO_LARGE", "비밀번호가 허용 길이를 초과했습니다.");
        if (request.password() != null && !request.password().isEmpty()
                && !SECRET_METHODS.contains(request.loginMethod()))
            throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_AUTOMATION_INVALID", "비밀번호는 자동 로그인 방식에서만 입력해 주세요.");
        if (length(request.loginInstructions()) > 2000 || length(request.testAccountLabel()) > 160
                || length(request.crawlScopeNotes()) > 4000 || length(request.testDataNotes()) > 4000)
            throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_SETUP_TOO_LARGE", "설정 메모가 허용 길이를 초과했습니다.");
        String notes = String.join(" ", clean(request.loginInstructions()), clean(request.testAccountLabel()),
                clean(request.crawlScopeNotes()), clean(request.testDataNotes()));
        if (SECRET_ASSIGNMENT.matcher(notes).find())
            throw error(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_SECRET_INPUT_NOT_ALLOWED",
                    "메모에 비밀번호·쿠키·토큰처럼 보이는 값이 있습니다. 비밀정보는 저장하지 마세요.");
        if (!request.testEnvironmentConfirmed())
            throw error(HttpStatus.BAD_REQUEST, "TEST_ENVIRONMENT_CONFIRMATION_REQUIRED",
                    "접속 권한이 있는 테스트 환경임을 확인해 주세요.");
    }

    private int length(String value) { return value == null ? 0 : value.length(); }

    public record SetupRequest(String targetUrl, String loginMethod, String loginInstructions,
            String testAccountLabel, String crawlScopeNotes, String testDataNotes,
            boolean testEnvironmentConfirmed, CrawlAutomation automation, String password, boolean clearPassword) {
        public SetupRequest(String targetUrl, String loginMethod, String loginInstructions,
                String testAccountLabel, String crawlScopeNotes, String testDataNotes, boolean testEnvironmentConfirmed) {
            this(targetUrl, loginMethod, loginInstructions, testAccountLabel, crawlScopeNotes, testDataNotes,
                    testEnvironmentConfirmed, null, null, false);
        }
        @Override public String toString() { return "PlaywrightSetupRequest[redacted]"; }
    }
    public record SetupView(String targetUrl, String loginMethod, String loginInstructions,
            String testAccountLabel, String crawlScopeNotes, String testDataNotes,
            boolean testEnvironmentConfirmed, boolean stale, String status, CrawlAutomation automation,
            boolean passwordConfigured) { }
}
