package com.autotest.test_management_service.application.service;

import java.io.IOException;
import com.autotest.test_management_service.exception.TestManagementException;
import static com.autotest.test_management_service.exception.TestManagementErrorCode.*;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.autotest.test_management_service.application.storage.FileStoragePort;
import com.autotest.test_management_service.domain.submission.FileFormat;
import com.autotest.test_management_service.domain.submission.FileMetadata;
import com.autotest.test_management_service.domain.submission.FileParser;
import com.autotest.test_management_service.domain.submission.ParsedContent;
import com.autotest.test_management_service.domain.submission.ProductId;
import com.autotest.test_management_service.domain.submission.StoredPath;
import com.autotest.test_management_service.domain.submission.Submission;
import com.autotest.test_management_service.domain.submission.SubmissionFile;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionStatus;
import com.autotest.test_management_service.domain.submission.SubmittedDocument;
import com.autotest.test_management_service.domain.vo.MemberId;
import com.autotest.test_management_service.domain.vo.SubmissionType;
import com.autotest.test_management_service.infrastructure.parser.DocumentFileParserFactory;
import com.autotest.test_management_service.infrastructure.parser.DocumentParsingException;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class SubmissionService {
    private static final Logger logger = LoggerFactory.getLogger(SubmissionService.class);
    private static final String EMPTY_EXCEL_REASON = "추출할 셀 내용이 없습니다";
    private static final String OCR_REQUIRED_REASON = "텍스트를 추출할 수 없음/OCR 필요";
    private static final String GENERIC_FAILURE_REASON = "문서에서 텍스트를 추출할 수 없습니다";
    private static final long MAX_FILE_SIZE_BYTES = 100L * 1024 * 1024;

    private final SubmissionPersistenceService submissionPersistenceService;
    private final FileStoragePort fileStoragePort;
    private final DocumentFileParserFactory documentFileParserFactory;
    private final FileTypeResolver fileTypeResolver;

    public Submission submit(MultipartFile file, MemberId memberId, ProductId productId) {
        return submit(file, com.autotest.test_management_service.domain.submission.SubmissionType.AGREEMENT, memberId, productId);
    }

    public Submission submit(
            MultipartFile file,
            com.autotest.test_management_service.domain.submission.SubmissionType role,
            MemberId memberId,
            ProductId productId
    ) {
        PreparedFile prepared = prepare(file);
        StoredPath storedPath = store(file, prepared);
        Submission uploadedSubmission = Submission.create(memberId, productId);
        try {
            submissionPersistenceService.saveUploaded(uploadedSubmission);
        } catch (RuntimeException persistenceFailure) {
            cleanupStoredFile(storedPath, persistenceFailure);
            throw persistenceFailure;
        }

        SubmittedDocument document;
        List<Integer> pageStarts = List.of();
        try (InputStream parserInput = fileStoragePort.load(storedPath)) {
            ParsedContent parsedContent = prepared.parser().parse(prepared.metadata(), parserInput);
            String extractedText = parsedContent.extractedText();
            pageStarts = parsedContent.pageStarts();
            document = document(uploadedSubmission.submissionId(), role, prepared, storedPath,
                    extractedText, SubmissionStatus.PARSED, null);
        } catch (Exception extractionFailure) {
            String reason = safeFailureReason(extractionFailure);
            document = document(uploadedSubmission.submissionId(), role, prepared, storedPath,
                    "", SubmissionStatus.FAILED, reason);
        }
        submissionPersistenceService.saveDocument(document);
        submissionPersistenceService.savePageStarts(document.fileId(), pageStarts);
        return submissionPersistenceService.findById(uploadedSubmission.submissionId()).orElseThrow();
    }

    public SubmittedDocument uploadAdditional(
            SubmissionId submissionId,
            MultipartFile file,
            com.autotest.test_management_service.domain.submission.SubmissionType role,
            MemberId memberId
    ) {
        Submission submission = submissionPersistenceService.findById(submissionId)
                .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
        if (!submission.memberId().equals(memberId)) {
            throw new TestManagementException(FORBIDDEN);
        }
        // A role may hold several files (e.g. user and administrator manuals); they are combined for verification.
        if (role.isCorePipelineRole() && submissionPersistenceService.isReplacementClosed(submissionId)) {
            throw new TestManagementException(DOCUMENT_SET_LOCKED);
        }

        PreparedFile prepared = prepare(file);
        StoredPath storedPath = store(file, prepared);
        try {
            String extractedText;
            SubmissionStatus status;
            String failureReason;
            List<Integer> pageStarts = List.of();
            try (InputStream parserInput = fileStoragePort.load(storedPath)) {
                ParsedContent parsed = prepared.parser().parse(prepared.metadata(), parserInput);
                extractedText = parsed.extractedText();
                pageStarts = parsed.pageStarts();
                status = SubmissionStatus.PARSED;
                failureReason = null;
            } catch (Exception extractionFailure) {
                extractedText = "";
                status = SubmissionStatus.FAILED;
                failureReason = safeFailureReason(extractionFailure);
            }
            SubmittedDocument saved = submissionPersistenceService.saveDocument(document(
                    submissionId, role, prepared, storedPath, extractedText, status, failureReason));
            submissionPersistenceService.savePageStarts(saved.fileId(), pageStarts);
            return saved;
        } catch (RuntimeException persistenceFailure) {
            cleanupStoredFile(storedPath, persistenceFailure);
            throw persistenceFailure;
        }
    }

    public SubmittedDocument replaceFailedDocument(
            SubmissionId submissionId,
            MultipartFile file,
            com.autotest.test_management_service.domain.submission.SubmissionType role,
            MemberId memberId
    ) {
        Submission submission = submissionPersistenceService.findById(submissionId)
                .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
        if (!submission.memberId().equals(memberId)) {
            throw new TestManagementException(FORBIDDEN);
        }
        // With several files of the role, the role-based endpoint replaces a failed one first.
        List<SubmittedDocument> ofRole = submissionPersistenceService.findDocumentsBySubmissionId(submissionId)
                .stream().filter(document -> document.role() == role).toList();
        SubmittedDocument failedDocument = ofRole.stream().filter(document -> document.status() == SubmissionStatus.FAILED)
                .findFirst().or(() -> ofRole.stream().findFirst())
                .orElseThrow(() -> new IllegalArgumentException("No document exists for submission role: " + role));
        return replaceDocument(submissionId, failedDocument, file);
    }

    public SubmittedDocument replaceDocument(SubmissionId submissionId, java.util.UUID fileId, MultipartFile file, MemberId memberId) {
        Submission submission = submissionPersistenceService.findById(submissionId)
                .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
        if (!submission.memberId().equals(memberId)) {
            throw new TestManagementException(FORBIDDEN);
        }
        SubmittedDocument current = submissionPersistenceService.findDocumentsBySubmissionId(submissionId).stream()
                .filter(document -> document.fileId().equals(fileId)).findFirst()
                .orElseThrow(() -> new TestManagementException(DOCUMENT_NOT_FOUND));
        return replaceDocument(submissionId, current, file);
    }

    public SubmittedDocument deleteDocument(SubmissionId submissionId, java.util.UUID fileId, MemberId memberId) {
        Submission submission = submissionPersistenceService.findById(submissionId)
                .orElseThrow(() -> new IllegalArgumentException("Submission not found"));
        if (!submission.memberId().equals(memberId)) {
            throw new TestManagementException(FORBIDDEN);
        }
        return submissionPersistenceService.deleteDocument(submissionId, fileId);
    }

    private SubmittedDocument replaceDocument(SubmissionId submissionId, SubmittedDocument failedDocument, MultipartFile file) {
        var role = failedDocument.role();
        // A BLOCKED core set may replace a parsed core document; new roles are replaceable only when FAILED.
        boolean blockedCoreReplacement = role.isCorePipelineRole()
                && submissionPersistenceService.isAiDeliveryBlocked(submissionId);
        if (failedDocument.status() != SubmissionStatus.FAILED && !blockedCoreReplacement) {
            throw new TestManagementException(DOCUMENT_REPLACE_NOT_ALLOWED);
        }

        PreparedFile prepared = prepare(file);
        StoredPath newStoredPath = store(file, prepared);
        String extractedText;
        SubmissionStatus status;
        String failureReason;
        List<Integer> pageStarts = List.of();
        try (InputStream parserInput = fileStoragePort.load(newStoredPath)) {
            ParsedContent parsed = prepared.parser().parse(prepared.metadata(), parserInput);
            extractedText = parsed.extractedText();
            pageStarts = parsed.pageStarts();
            status = SubmissionStatus.PARSED;
            failureReason = null;
        } catch (Exception extractionFailure) {
            extractedText = "";
            status = SubmissionStatus.FAILED;
            failureReason = safeFailureReason(extractionFailure);
        }

        if (status != SubmissionStatus.PARSED || extractedText.isBlank()) {
            RuntimeException replacementFailure = new IllegalArgumentException(
                    failureReason == null ? GENERIC_FAILURE_REASON : failureReason);
            cleanupStoredFile(newStoredPath, replacementFailure);
            throw replacementFailure;
        }

        // Keep the replaced file's place in the role's upload order.
        SubmittedDocument replacement = document(submissionId, role, prepared, newStoredPath,
                extractedText, status, failureReason, failedDocument.uploadedAt());
        try {
            submissionPersistenceService.replaceFailedDocument(
                    failedDocument.fileId(), failedDocument.storedPath(), replacement);
        } catch (RuntimeException persistenceFailure) {
            cleanupStoredFile(newStoredPath, persistenceFailure);
            throw persistenceFailure;
        }
        submissionPersistenceService.savePageStarts(replacement.fileId(), pageStarts);

        return replacement;
    }

    public List<SubmittedDocument> findDocumentsBySubmissionId(SubmissionId id) {
        return submissionPersistenceService.findDocumentsBySubmissionId(id);
    }

    /** 08 회귀: 01 업로드와 같은 검사·저장·파서로 글자를 뽑는다. 01 문서(submission_files)에는 넣지 않는다. */
    public record ExtractedUpload(String filename, StoredPath storedPath, String text) {}

    public ExtractedUpload extractUpload(MultipartFile file) {
        PreparedFile prepared = prepare(file);
        StoredPath storedPath = store(file, prepared);
        try (InputStream parserInput = fileStoragePort.load(storedPath)) {
            String text = prepared.parser().parse(prepared.metadata(), parserInput).extractedText();
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException(GENERIC_FAILURE_REASON);
            }
            return new ExtractedUpload(prepared.originalFilename(), storedPath, text);
        } catch (Exception extractionFailure) {
            RuntimeException failure = new IllegalArgumentException(safeFailureReason(extractionFailure));
            cleanupStoredFile(storedPath, failure);
            throw failure;
        }
    }

    private PreparedFile prepare(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new TestManagementException(DOCUMENT_EMPTY);
        }
        if (file.getSize() > MAX_FILE_SIZE_BYTES) {
            throw new TestManagementException(DOCUMENT_TOO_LARGE);
        }

        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new TestManagementException(DOCUMENT_FILENAME_REQUIRED);
        }

        String contentType = file.getContentType() == null ? "application/octet-stream" : file.getContentType();
        SubmissionType type = fileTypeResolver.resolve(originalFilename, contentType);

        int extensionSeparator = originalFilename.lastIndexOf('.');
        String extension = originalFilename.substring(extensionSeparator + 1);
        FileFormat format = FileFormat.fromExtension(extension);
        FileParser parser = documentFileParserFactory.getParser(format);
        FileMetadata metadata = new FileMetadata(originalFilename, file.getSize(), "dummy-checksum", contentType);
        return new PreparedFile(originalFilename, contentType, type, format, parser, metadata);
    }

    private StoredPath store(MultipartFile file, PreparedFile prepared) {
        try (InputStream storageInput = file.getInputStream()) {
            return fileStoragePort.store(storageInput, prepared.originalFilename(), prepared.contentType());
        } catch (IOException exception) {
            throw new TestManagementException(DOCUMENT_STORAGE_UNAVAILABLE, exception);
        } catch (RuntimeException exception) {
            throw new TestManagementException(DOCUMENT_STORAGE_UNAVAILABLE, exception);
        }
    }

    private SubmittedDocument document(
            SubmissionId submissionId,
            com.autotest.test_management_service.domain.submission.SubmissionType role,
            PreparedFile prepared,
            StoredPath storedPath,
            String extractedText,
            SubmissionStatus status,
            String failureReason
    ) {
        return document(submissionId, role, prepared, storedPath, extractedText, status, failureReason, Instant.now());
    }

    private SubmittedDocument document(
            SubmissionId submissionId,
            com.autotest.test_management_service.domain.submission.SubmissionType role,
            PreparedFile prepared,
            StoredPath storedPath,
            String extractedText,
            SubmissionStatus status,
            String failureReason,
            Instant uploadedAt
    ) {
        SubmissionFile submissionFile = SubmissionFile.create(role, prepared.metadata(), prepared.format())
            .assignStoredPath(storedPath);
        return new SubmittedDocument(
            submissionFile.id().value(), submissionId, submissionFile.submissionType(), prepared.fileType(), submissionFile.fileFormat(),
                prepared.originalFilename(), prepared.contentType(), storedPath,
                extractedText, status, failureReason, uploadedAt);
    }

    private void cleanupStoredFile(StoredPath storedPath, RuntimeException persistenceFailure) {
        try {
            submissionPersistenceService.scheduleCleanup(storedPath);
        } catch (RuntimeException schedulingFailure) {
            persistenceFailure.addSuppressed(schedulingFailure);
            try {
                fileStoragePort.delete(storedPath);
            } catch (RuntimeException cleanupFailure) {
                persistenceFailure.addSuppressed(cleanupFailure);
                logger.warn("Unreferenced document cleanup could not be scheduled or completed ({})",
                        cleanupFailure.getClass().getSimpleName());
            }
        }
    }

    public java.util.Optional<Submission> findById(SubmissionId id) {
        return submissionPersistenceService.findById(id);
    }

    private String safeFailureReason(Exception exception) {
        if (exception instanceof DocumentParsingException) {
            if (EMPTY_EXCEL_REASON.equals(exception.getMessage())) {
                return EMPTY_EXCEL_REASON;
            }
            if (OCR_REQUIRED_REASON.equals(exception.getMessage())) {
                return OCR_REQUIRED_REASON;
            }
        }
        return GENERIC_FAILURE_REASON;
    }

    private record PreparedFile(
            String originalFilename,
            String contentType,
            SubmissionType fileType,
            FileFormat format,
            FileParser parser,
            FileMetadata metadata
    ) {
    }
}