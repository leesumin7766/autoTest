package com.autotest.test_management_service.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import com.autotest.test_management_service.Application;
import com.autotest.test_management_service.application.service.DocumentDigest;
import com.autotest.test_management_service.application.service.SubmissionPersistenceService;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionStatus;
import com.autotest.test_management_service.domain.submission.SubmissionType;

@SpringBootTest(
        classes = Application.class,
        properties = {
                "spring.datasource.username=test",
                "spring.datasource.password=test",
                "spring.jpa.hibernate.ddl-auto=validate",
                "s3.endpoint=http://localhost:8333",
                "s3.access-key=integration-test",
                "s3.secret-key=integration-test",
                "s3.enabled=false"
        }
)
@Transactional
class SubmissionNewRoleIntegrationTest {
    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", SubmissionNewRoleIntegrationTest::isolatedDatabaseUrl);
    }

    private static String isolatedDatabaseUrl() {
        String databaseUrl = System.getenv().getOrDefault(
                "AUTOTEST_TEST_DATABASE_URL", "jdbc:postgresql://localhost:5432/autotest_test");
        URI databaseUri = URI.create(databaseUrl.substring("jdbc:".length()));
        if ("/autotest".equalsIgnoreCase(databaseUri.getPath())) {
            throw new IllegalStateException("Integration tests must not use the autotest database");
        }
        return databaseUrl;
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SubmissionPersistenceService submissionPersistenceService;

    private UUID submissionId;

    @BeforeEach
    void seedSubmission() {
        submissionId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO submissions (submission_id, member_id, product_id, status, uploaded_at)
                VALUES (?, 8201, 1, 'UPLOADED', now())
                """, submissionId);
    }

    @Test
    void failedNewRoleDocumentDoesNotFailTheCoreSet() {
        insertDocument("AGREEMENT", "PARSED", "agreement body");
        insertDocument("FUNCTION_LIST", "PARSED", "function list body");
        insertDocument("MANUAL", "PARSED", "manual body");
        insertDocument("CONSULTATION", "FAILED", "");

        SubmissionId id = SubmissionId.of(submissionId);
        assertEquals(SubmissionStatus.PARSED, submissionPersistenceService.refreshSetStatus(id).status());
        assertEquals("FAILED", documentStatus("CONSULTATION"));
    }

    @Test
    void newRoleDocumentsAreExcludedFromDeliveryAndDoNotBlockReadiness() {
        insertDocument("FUNCTION_LIST", "PARSED", "function list body");
        insertDocument("CONSULTATION", "PARSED", "consultation body");
        insertDocument("PRODUCT_INFO", "FAILED", "");
        insertDocument("PRODUCT_DESCRIPTION", "PARSED", "description body");
        SubmissionId id = SubmissionId.of(submissionId);
        assertFalse(submissionPersistenceService.claimAiDelivery(id).isPresent());

        insertDocument("MANUAL", "PARSED", "manual body");
        var claim = submissionPersistenceService.claimAiDelivery(id);
        assertTrue(claim.isPresent());
        assertEquals(List.of(SubmissionType.FUNCTION_LIST, SubmissionType.MANUAL),
                claim.get().documents().stream().map(document -> document.role()).sorted().toList());
        assertEquals(2, submissionPersistenceService.deliveryDocuments(
                submissionPersistenceService.findDocumentsBySubmissionId(id)).size());
    }

    @Test
    void newRoleDocumentsDoNotChangeDocumentDigest() {
        insertDocument("AGREEMENT", "PARSED", "agreement body");
        insertDocument("FUNCTION_LIST", "PARSED", "function list body");
        insertDocument("MANUAL", "PARSED", "manual body");
        SubmissionId id = SubmissionId.of(submissionId);
        String before = DocumentDigest.of(submissionPersistenceService.deliveryDocuments(
                submissionPersistenceService.findDocumentsBySubmissionId(id)));

        insertDocument("CONSULTATION", "PARSED", "consultation body");
        insertDocument("PRODUCT_INFO", "FAILED", "");
        insertDocument("PRODUCT_DESCRIPTION", "PARSED", "description body");
        String after = DocumentDigest.of(submissionPersistenceService.deliveryDocuments(
                submissionPersistenceService.findDocumentsBySubmissionId(id)));

        assertEquals(before, after);
    }

    @Test
    void manualAloneIsEnoughToStartVerification() {
        insertDocument("MANUAL", "PARSED", "manual body");
        var claim = submissionPersistenceService.claimAiDelivery(SubmissionId.of(submissionId));
        assertTrue(claim.isPresent());
        assertEquals(List.of(SubmissionType.MANUAL), claim.get().documents().stream().map(document -> document.role()).toList());
    }

    @Test
    void severalManualsAreSentAsOneDocumentInUploadOrder() {
        UUID first = insertDocument("MANUAL", "PARSED", "user manual body", "사용자 매뉴얼.pdf", 1);
        insertDocument("MANUAL", "PARSED", "admin manual body", "관리자 매뉴얼.pdf", 2);
        insertDocument("FUNCTION_LIST", "PARSED", "function list body");

        var documents = submissionPersistenceService.deliveryDocuments(
                submissionPersistenceService.findDocumentsBySubmissionId(SubmissionId.of(submissionId)));
        var manual = documents.stream().filter(document -> document.role() == SubmissionType.MANUAL).toList();
        assertEquals(1, manual.size());
        assertEquals(first, manual.getFirst().fileId());
        assertEquals("[파일 1/2: 사용자 매뉴얼.pdf]\nuser manual body\n\n[파일 2/2: 관리자 매뉴얼.pdf]\nadmin manual body",
                manual.getFirst().extractedText());
        assertEquals(SubmissionStatus.PARSED, manual.getFirst().status());
        assertTrue(SubmissionPersistenceService.isCompleteDeliverySet(documents));
        assertTrue(submissionPersistenceService.claimAiDelivery(SubmissionId.of(submissionId)).isPresent());
    }

    @Test
    void oneUnreadableManualHoldsVerification() {
        insertDocument("MANUAL", "PARSED", "user manual body", "a.pdf", 1);
        insertDocument("MANUAL", "FAILED", "", "b.pdf", 2);
        SubmissionId id = SubmissionId.of(submissionId);
        assertFalse(submissionPersistenceService.claimAiDelivery(id).isPresent());
        assertEquals(SubmissionStatus.FAILED, submissionPersistenceService.refreshSetStatus(id).status());
    }

    @Test
    void aSingleFileKeepsItsDigestSoVerifiedSetsStayValid() {
        insertDocument("FUNCTION_LIST", "PARSED", "function list body");
        insertDocument("MANUAL", "PARSED", "manual body");
        var raw = submissionPersistenceService.findDocumentsBySubmissionId(SubmissionId.of(submissionId));
        assertEquals(DocumentDigest.of(raw), DocumentDigest.of(submissionPersistenceService.deliveryDocuments(raw)));
    }

    @Test
    void aFileCanBeRemovedUntilVerificationStarts() {
        UUID keep = insertDocument("MANUAL", "PARSED", "manual body", "a.pdf", 1);
        UUID remove = insertDocument("MANUAL", "PARSED", "wrong manual", "b.pdf", 2);
        SubmissionId id = SubmissionId.of(submissionId);

        submissionPersistenceService.deleteDocument(id, remove);
        assertEquals(List.of(keep), submissionPersistenceService.findDocumentsBySubmissionId(id).stream()
                .map(document -> document.fileId()).toList());

        jdbcTemplate.update("INSERT INTO submission_ai_deliveries (submission_id, status, attempt_count, updated_at) "
                + "VALUES (?, 'DELIVERED', 1, now())", submissionId);
        var locked = org.junit.jupiter.api.Assertions.assertThrows(
                com.autotest.test_management_service.exception.TestManagementException.class,
                () -> submissionPersistenceService.deleteDocument(id, keep));
        assertEquals(com.autotest.test_management_service.exception.TestManagementErrorCode.DOCUMENT_SET_LOCKED.getMessage(),
                locked.getMessage());
        assertEquals(1, submissionPersistenceService.findDocumentsBySubmissionId(id).size());
    }

    private void insertDocument(String role, String status, String extractedText) {
        jdbcTemplate.update("""
                INSERT INTO submission_files (file_id, submission_id, role, file_type, file_format, original_filename,
                    mime_type, stored_path, extracted_text, status, uploaded_at)
                VALUES (?, ?, ?, 'PDF', 'PDF', ?, 'application/pdf', 's3://autotest-docs/test', ?, ?, now())
                """, UUID.randomUUID(), submissionId, role, role + ".pdf", extractedText, status);
    }

    private UUID insertDocument(String role, String status, String extractedText, String filename, int minute) {
        UUID fileId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO submission_files (file_id, submission_id, role, file_type, file_format, original_filename, "
                + "mime_type, stored_path, extracted_text, status, uploaded_at) VALUES (?, ?, ?, 'PDF', 'PDF', ?, 'application/pdf', "
                + "'s3://autotest-docs/test', ?, ?, timestamptz '2026-12-21 09:00:00+00' + (? * interval '1 minute'))",
                fileId, submissionId, role, filename, extractedText, status, minute);
        return fileId;
    }

    private String documentStatus(String role) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM submission_files WHERE submission_id = ? AND role = ?",
                String.class, submissionId, role);
    }
}
