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

    private void insertDocument(String role, String status, String extractedText) {
        jdbcTemplate.update("""
                INSERT INTO submission_files (file_id, submission_id, role, file_type, file_format, original_filename,
                    mime_type, stored_path, extracted_text, status, uploaded_at)
                VALUES (?, ?, ?, 'PDF', 'PDF', ?, 'application/pdf', 's3://autotest-docs/test', ?, ?, now())
                """, UUID.randomUUID(), submissionId, role, role + ".pdf", extractedText, status);
    }

    private String documentStatus(String role) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM submission_files WHERE submission_id = ? AND role = ?",
                String.class, submissionId, role);
    }
}
