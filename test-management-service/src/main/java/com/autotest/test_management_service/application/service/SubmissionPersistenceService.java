package com.autotest.test_management_service.application.service;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.autotest.test_management_service.domain.submission.StoredPath;
import com.autotest.test_management_service.domain.submission.Submission;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionRepository;
import com.autotest.test_management_service.domain.submission.SubmissionStatus;
import com.autotest.test_management_service.domain.submission.SubmissionType;
import com.autotest.test_management_service.domain.submission.SubmittedDocument;
import com.autotest.test_management_service.domain.submission.SubmittedDocumentRepository;
import com.autotest.test_management_service.infrastructure.persistence.S3CleanupOutboxRepository;

@Service
public class SubmissionPersistenceService {
    // Longer than the AI HTTP read timeout so a live attempt is never claimed twice.
    public static final java.time.Duration AI_DELIVERY_LEASE = java.time.Duration.ofSeconds(45);
    // 매뉴얼만 필수. 기능리스트·시험합의서는 없어도 진행하고 사전 점검이 경고로 알린다.
    private static final List<SubmissionType> REQUIRED_ROLES = List.of(SubmissionType.MANUAL);

    private final SubmissionRepository submissionRepository;
    private final SubmittedDocumentRepository submittedDocumentRepository;
    private final S3CleanupOutboxRepository cleanupOutboxRepository;
    private final JdbcTemplate jdbcTemplate;

    public SubmissionPersistenceService(
            SubmissionRepository submissionRepository,
            SubmittedDocumentRepository submittedDocumentRepository,
            S3CleanupOutboxRepository cleanupOutboxRepository,
            JdbcTemplate jdbcTemplate
    ) {
        this.submissionRepository = submissionRepository;
        this.submittedDocumentRepository = submittedDocumentRepository;
        this.cleanupOutboxRepository = cleanupOutboxRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public Submission saveUploaded(Submission submission) {
        return submissionRepository.save(submission);
    }

    @Transactional(readOnly = true)
    public Optional<Submission> findById(SubmissionId id) {
        return submissionRepository.findById(id);
    }

    @Transactional
    public SubmittedDocument saveDocument(SubmittedDocument document) {
        if (document.role().isCorePipelineRole()) {
            // Same lock as claimAiDelivery: a core file cannot slip into a set whose verification already started.
            submissionRepository.findByIdForUpdate(document.submissionId())
                    .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
            if (isReplacementClosed(document.submissionId())) {
                throw new com.autotest.test_management_service.exception.TestManagementException(
                        com.autotest.test_management_service.exception.TestManagementErrorCode.DOCUMENT_SET_LOCKED);
            }
        }
        SubmittedDocument saved = submittedDocumentRepository.save(document);
        refreshSetStatus(document.submissionId());
        return saved;
    }

    @Transactional
        public SubmittedDocument replaceFailedDocument(
            UUID previousFileId,
            StoredPath previousStoredPath,
            SubmittedDocument replacement
        ) {
            Submission submission = submissionRepository.findByIdForUpdate(replacement.submissionId())
                    .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
            // Only the core pipeline's delivery state locks replacement; new roles are not part of that delivery.
            boolean corePipeline = replacement.role().isCorePipelineRole();
            if (corePipeline && isReplacementClosed(replacement.submissionId())) {
                throw new IllegalStateException("Document replacement is closed after AI delivery starts");
            }
            boolean blocked = corePipeline && isAiDeliveryBlocked(replacement.submissionId());
            SubmissionStatus expectedStatus = submittedDocumentRepository
                    .findBySubmissionId(replacement.submissionId()).stream()
                    .filter(document -> document.fileId().equals(previousFileId))
                    .map(SubmittedDocument::status)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Document changed before replacement"));
            if (!submittedDocumentRepository.replaceDocument(previousFileId, expectedStatus, replacement)) {
                throw new IllegalStateException("Document changed before replacement");
            }
            if (blocked) {
                jdbcTemplate.update("""
                        UPDATE submission_ai_deliveries
                        SET status = 'NOT_READY', preflight_result = NULL, block_reasons = NULL,
                            blocked_at = NULL, last_error = NULL, updated_at = now()
                        WHERE submission_id = ? AND status = 'BLOCKED'
                        """, replacement.submissionId().value());
            }
            refreshSetStatus(submission, replacement.submissionId());
        cleanupOutboxRepository.schedule(previousStoredPath);
        return replacement;
    }

    /** Removes one uploaded file. Core files can be removed only while the set has not gone to verification. */
    @Transactional
    public SubmittedDocument deleteDocument(SubmissionId submissionId, UUID fileId) {
        Submission submission = submissionRepository.findByIdForUpdate(submissionId)
                .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
        SubmittedDocument document = submittedDocumentRepository.findBySubmissionId(submissionId).stream()
                .filter(candidate -> candidate.fileId().equals(fileId)).findFirst()
                .orElseThrow(() -> new com.autotest.test_management_service.exception.TestManagementException(
                        com.autotest.test_management_service.exception.TestManagementErrorCode.DOCUMENT_NOT_FOUND));
        boolean corePipeline = document.role().isCorePipelineRole();
        if (corePipeline && isReplacementClosed(submissionId)) {
            throw new com.autotest.test_management_service.exception.TestManagementException(
                    com.autotest.test_management_service.exception.TestManagementErrorCode.DOCUMENT_SET_LOCKED);
        }
        boolean blocked = corePipeline && isAiDeliveryBlocked(submissionId);
        if (!submittedDocumentRepository.deleteDocument(fileId, submissionId)) {
            throw new IllegalStateException("Document changed before deletion");
        }
        if (blocked) {
            jdbcTemplate.update("""
                    UPDATE submission_ai_deliveries
                    SET status = 'NOT_READY', preflight_result = NULL, block_reasons = NULL,
                        blocked_at = NULL, last_error = NULL, updated_at = now()
                    WHERE submission_id = ? AND status = 'BLOCKED'
                    """, submissionId.value());
        }
        refreshSetStatus(submission, submissionId);
        cleanupOutboxRepository.schedule(document.storedPath());
        return document;
    }

    /** Where each PDF page starts in the extracted text. Optional metadata: formats without pages store nothing. */
    @Transactional
    public void savePageStarts(UUID fileId, List<Integer> pageStarts) {
        if (pageStarts == null || pageStarts.isEmpty()) {
            return;
        }
        jdbcTemplate.update("INSERT INTO submission_file_pages (file_id, page_starts) VALUES (?, ?) "
                + "ON CONFLICT (file_id) DO UPDATE SET page_starts = EXCLUDED.page_starts",
                fileId, pageStarts.toArray(Integer[]::new));
    }

    @Transactional(readOnly = true)
    public java.util.Map<UUID, List<Integer>> pageStarts(SubmissionId submissionId) {
        java.util.Map<UUID, List<Integer>> pages = new java.util.HashMap<>();
        jdbcTemplate.query("SELECT p.file_id, p.page_starts FROM submission_file_pages p "
                + "JOIN submission_files f ON f.file_id = p.file_id WHERE f.submission_id = ?", rs -> {
                    Integer[] starts = (Integer[]) rs.getArray(2).getArray();
                    pages.put(rs.getObject(1, UUID.class), List.of(starts));
                }, submissionId.value());
        return pages;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void scheduleCleanup(StoredPath storedPath) {
        cleanupOutboxRepository.schedule(storedPath);
    }

    @Transactional(readOnly = true)
    public List<SubmittedDocument> findDocumentsBySubmissionId(SubmissionId id) {
        return submittedDocumentRepository.findBySubmissionId(id);
    }

    @Transactional(readOnly = true)
    public boolean hasDocumentForRole(SubmissionId id, SubmissionType role) {
        return submittedDocumentRepository.existsBySubmissionIdAndRole(id, role);
    }

    @Transactional
    public Submission refreshSetStatus(SubmissionId id) {
        Submission submission = submissionRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
        return refreshSetStatus(submission, id);
    }

    @Transactional
    public Optional<DeliveryClaim> claimAiDelivery(SubmissionId id) {
        Submission submission = submissionRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
        List<SubmittedDocument> documents = deliveryDocuments(submittedDocumentRepository.findBySubmissionId(id));
        if (!hasAllReadyDocuments(documents)) {
            return Optional.empty();
        }
        jdbcTemplate.update("""
                INSERT INTO submission_ai_deliveries (submission_id, status, attempt_count, updated_at)
                VALUES (?, 'NOT_READY', 0, now())
                ON CONFLICT (submission_id) DO NOTHING
                """, id.value());
        List<Integer> attempts = jdbcTemplate.query("""
                UPDATE submission_ai_deliveries
                SET status = 'PENDING', attempt_count = attempt_count + 1, last_error = NULL, updated_at = now()
                WHERE submission_id = ? AND status NOT IN ('DELIVERED', 'BLOCKED')
                  AND (status <> 'PENDING' OR updated_at < now() - (?::double precision * interval '1 second'))
                RETURNING attempt_count
                """, (resultSet, rowNumber) -> resultSet.getInt(1), id.value(), (double) AI_DELIVERY_LEASE.toSeconds());
        if (attempts.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new DeliveryClaim(submission, documents, attempts.getFirst()));
    }

    private Submission refreshSetStatus(Submission submission, SubmissionId id) {
        List<SubmittedDocument> documents = submittedDocumentRepository.findBySubmissionId(id);
        EnumSet<SubmissionType> parsedRoles = EnumSet.noneOf(SubmissionType.class);
        boolean failed = false;
        for (SubmittedDocument document : documents) {
            if (!document.role().isCorePipelineRole()) {
                continue;
            }
            if (document.status() == SubmissionStatus.FAILED) {
                failed = true;
            } else if (document.status() == SubmissionStatus.PARSED
                    && document.extractedText() != null && !document.extractedText().isBlank()) {
                parsedRoles.add(document.role());
            }
        }
        SubmissionStatus status = failed ? SubmissionStatus.FAILED
                : parsedRoles.containsAll(REQUIRED_ROLES) ? SubmissionStatus.PARSED : SubmissionStatus.UPLOADED;
        return submissionRepository.save(submission.withProcessingStatus(status));
    }

    private boolean hasAllReadyDocuments(List<SubmittedDocument> documents) {
        return isCompleteDeliverySet(documents);
    }

    /**
     * The verified set as AI, menu tree and TC generation see it: one document per core role (files of a role
     * combined by {@link RoleDocuments}), a manual present, and every document readable.
     */
    public static boolean isCompleteDeliverySet(List<SubmittedDocument> documents) {
        EnumSet<SubmissionType> roles = EnumSet.noneOf(SubmissionType.class);
        for (SubmittedDocument document : documents) {
            if (!document.role().isCorePipelineRole() || !roles.add(document.role()) || !RoleDocuments.readable(document)) {
                return false;
            }
        }
        return roles.containsAll(REQUIRED_ROLES);
    }

    /**
     * The core documents sent for verification, one per role: several files of a role become one document.
     * An unreadable optional agreement file is treated as omitted; manual and function-list files still gate preflight.
     */
    public List<SubmittedDocument> deliveryDocuments(List<SubmittedDocument> documents) {
        return RoleDocuments.combine(documents.stream().filter(document -> document.role().isCorePipelineRole()
                && (document.role() != SubmissionType.AGREEMENT || RoleDocuments.readable(document))).toList());
    }

    @Transactional(readOnly = true)
    public boolean isAiDeliveryBlocked(SubmissionId id) {
        Boolean blocked = jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM submission_ai_deliveries WHERE submission_id = ? AND status = 'BLOCKED')
                """, Boolean.class, id.value());
        return Boolean.TRUE.equals(blocked);
    }

    // BLOCKED and the NOT_READY state left by a blocked replacement stay replaceable; a live or finished delivery does not.
    public boolean isReplacementClosed(SubmissionId id) {
        Boolean closed = jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM submission_ai_deliveries
                    WHERE submission_id = ? AND (status IN ('PENDING', 'DELIVERED')
                        OR (attempt_count > 0 AND status NOT IN ('BLOCKED', 'NOT_READY')))
                )
                """, Boolean.class, id.value());
        return Boolean.TRUE.equals(closed);
    }

    public record DeliveryClaim(Submission submission, List<SubmittedDocument> documents, int attempt) {
        public DeliveryClaim {
            documents = List.copyOf(documents);
        }
    }
}
