package com.autotest.test_management_service.presentation.controller;

import java.util.List;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.autotest.test_management_service.application.service.AiDocumentDeliveryService;
import com.autotest.test_management_service.application.service.SubmissionService;
import com.autotest.test_management_service.domain.submission.ProductId;
import com.autotest.test_management_service.domain.submission.Submission;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.autotest.test_management_service.domain.submission.SubmissionStatus;
import com.autotest.test_management_service.domain.submission.SubmittedDocument;
import com.autotest.test_management_service.domain.vo.MemberId;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/submissions")
@RequiredArgsConstructor
public class SubmissionController {

    private final SubmissionService submissionService;
    private final AiDocumentDeliveryService aiDocumentDeliveryService;
    private final com.autotest.test_management_service.application.service.SubmissionWorkspaceService workspaces;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<SubmissionResponse> submit(
            @RequestPart("file") MultipartFile file,
            @RequestParam("productId") Long productId,
            @RequestParam(value = "workspaceName", required = false) String workspaceName,
                @RequestParam(value = "role", required = false) com.autotest.test_management_service.domain.submission.SubmissionType role,
            @RequestParam(value = "deliver", defaultValue = "true") boolean deliver,
            @RequestHeader("X-Member-Id") Long memberId
    ) {
        String name=workspaceName==null?null:com.autotest.test_management_service.application.service.SubmissionWorkspaceService.validName(workspaceName);
        Submission submission = submissionService.submit(
                file,
                role == null ? com.autotest.test_management_service.domain.submission.SubmissionType.AGREEMENT : role,
                new MemberId(memberId),
                new ProductId(productId)
        );
        workspaces.update(submission.submissionId().value(),memberId,name==null?"시험 작업 "+submission.submissionId().value().toString().substring(0,8):name,"documents");
        // deliver=false: the screen uploads several files first and starts verification once at the end.
        AiDocumentDeliveryService.DeliveryResult delivery = deliver
                ? aiDocumentDeliveryService.deliverIfReady(submission.submissionId())
                : aiDocumentDeliveryService.getStatus(submission.submissionId().value());
        return ResponseEntity.ok(SubmissionResponse.from(
            submission,
            submissionService.findDocumentsBySubmissionId(submission.submissionId()),
            delivery));
        }

        @PostMapping(path = "/{id}/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
        public ResponseEntity<UploadedDocumentResponse> uploadAdditional(
            @PathVariable UUID id,
            @RequestPart("file") MultipartFile file,
            @RequestParam("role") com.autotest.test_management_service.domain.submission.SubmissionType role,
            @RequestParam(value = "deliver", defaultValue = "true") boolean deliver,
            @RequestHeader("X-Member-Id") Long memberId
        ) {
        SubmissionId submissionId = SubmissionId.of(id);
        SubmittedDocument document = submissionService.uploadAdditional(
            submissionId, file, role, new MemberId(memberId));
        return ResponseEntity.ok(UploadedDocumentResponse.from(document, delivery(id, deliver)));
    }

    /** Replaces one file of a role that holds several. Same rules as the role-based replacement. */
    @PostMapping(path = "/{id}/documents/{fileId}/replace", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<UploadedDocumentResponse> replaceDocument(
            @PathVariable UUID id,
            @PathVariable UUID fileId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "deliver", defaultValue = "true") boolean deliver,
            @RequestHeader("X-Member-Id") Long memberId
    ) {
        SubmissionId submissionId = SubmissionId.of(id);
        SubmittedDocument current = owned(id, memberId).stream().filter(document -> document.fileId().equals(fileId)).findFirst()
                .orElseThrow(() -> new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.RESOURCE_NOT_FOUND));
        if (current.role().isCorePipelineRole() && deliveryClosed(id)) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.STATE_CONFLICT);
        }
        SubmittedDocument document = submissionService.replaceDocument(submissionId, fileId, file, new MemberId(memberId));
        return ResponseEntity.ok(UploadedDocumentResponse.from(document, delivery(id, deliver)));
    }

    /** Removes one uploaded file; a core file only before verification starts. */
    @org.springframework.web.bind.annotation.DeleteMapping("/{id}/documents/{fileId}")
    public ResponseEntity<SubmissionResponse> deleteDocument(
            @PathVariable UUID id,
            @PathVariable UUID fileId,
            @RequestHeader("X-Member-Id") Long memberId
    ) {
        owned(id, memberId);
        SubmissionId submissionId = SubmissionId.of(id);
        submissionService.deleteDocument(submissionId, fileId, new MemberId(memberId));
        Submission submission = submissionService.findById(submissionId).orElseThrow();
        return ResponseEntity.ok(SubmissionResponse.from(submission,
                submissionService.findDocumentsBySubmissionId(submissionId), aiDocumentDeliveryService.getStatus(id)));
    }

    private List<SubmittedDocument> owned(UUID id, Long memberId) {
        Submission submission = submissionService.findById(SubmissionId.of(id))
                .orElseThrow(() -> new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.RESOURCE_NOT_FOUND));
        if (!submission.memberId().equals(new MemberId(memberId))) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.ACCESS_DENIED);
        }
        return submissionService.findDocumentsBySubmissionId(submission.submissionId());
    }

    private AiDocumentDeliveryService.DeliveryResult delivery(UUID id, boolean deliver) {
        return deliver ? aiDocumentDeliveryService.deliverIfReady(SubmissionId.of(id)) : aiDocumentDeliveryService.getStatus(id);
    }

    private boolean deliveryClosed(UUID id) {
        AiDocumentDeliveryService.DeliveryResult delivery = aiDocumentDeliveryService.getStatus(id);
        return "PENDING".equals(delivery.status()) || "DELIVERED".equals(delivery.status())
                || (delivery.attempts() > 0 && !"BLOCKED".equals(delivery.status())
                    && !"NOT_READY".equals(delivery.status()));
    }

    @PostMapping(path = "/{id}/files/{role}/replace", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<UploadedDocumentResponse> replaceFailedDocument(
            @PathVariable UUID id,
            @PathVariable com.autotest.test_management_service.domain.submission.SubmissionType role,
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "deliver", defaultValue = "true") boolean deliver,
            @RequestHeader("X-Member-Id") Long memberId
    ) {
        SubmissionId submissionId = SubmissionId.of(id);
        Submission submission = submissionService.findById(submissionId).orElse(null);
        if (submission == null) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.RESOURCE_NOT_FOUND);
        }
        if (!submission.memberId().equals(new MemberId(memberId))) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.ACCESS_DENIED);
        }
        AiDocumentDeliveryService.DeliveryResult delivery = aiDocumentDeliveryService.getStatus(id);
        boolean closed = "PENDING".equals(delivery.status()) || "DELIVERED".equals(delivery.status())
                || (delivery.attempts() > 0 && !"BLOCKED".equals(delivery.status())
                    && !"NOT_READY".equals(delivery.status()));
        // New roles are outside the AI delivery, so their replacement is not closed by it.
        if (closed && role.isCorePipelineRole()) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.STATE_CONFLICT);
        }
        SubmittedDocument document = submissionService.replaceFailedDocument(
                submissionId, file, role, new MemberId(memberId));
        return ResponseEntity.ok(UploadedDocumentResponse.from(document, delivery(id, deliver)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<SubmissionResponse> findById(@PathVariable UUID id,
            @RequestHeader("X-Member-Id") Long memberId) {
        Submission submission = submissionService.findById(SubmissionId.of(id))
                .orElseThrow(() -> new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.RESOURCE_NOT_FOUND));
        if (!submission.memberId().equals(new MemberId(memberId))) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.ACCESS_DENIED);
        }
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(SubmissionResponse.from(
                submission,
                submissionService.findDocumentsBySubmissionId(submission.submissionId()),
                aiDocumentDeliveryService.getStatus(id)));
    }

    @PostMapping("/{id}/ai-delivery/retry")
    public ResponseEntity<AiDocumentDeliveryService.DeliveryResult> retryAiDelivery(
            @PathVariable UUID id,
            @RequestHeader("X-Member-Id") Long memberId
    ) {
        Submission submission = submissionService.findById(SubmissionId.of(id)).orElse(null);
        if (submission == null) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.RESOURCE_NOT_FOUND);
        }
        if (!submission.memberId().equals(new MemberId(memberId))) {
            throw new com.autotest.common_lib.exception.CommonException(com.autotest.common_lib.exception.CommonErrorCode.ACCESS_DENIED);
        }
        return ResponseEntity.ok(aiDocumentDeliveryService.deliverIfReady(SubmissionId.of(id)));
    }

    public record SubmissionResponse(
            UUID submissionId,
            SubmissionStatus status,
            String failureReason,
                List<UploadedDocumentResponse> documents,
                AiDocumentDeliveryService.DeliveryResult aiDelivery
    ) {
            private static SubmissionResponse from(
                Submission submission,
                List<SubmittedDocument> documents,
                AiDocumentDeliveryService.DeliveryResult aiDelivery
            ) {
                String failureReason = documents.stream()
                    .filter(document -> document.status() == SubmissionStatus.FAILED)
                    .map(SubmittedDocument::failureReason)
                    .filter(reason -> reason != null && !reason.isBlank())
                    .findFirst()
                    .orElse(null);
            return new SubmissionResponse(
                    submission.submissionId().value(),
                    submission.status(),
                    failureReason,
                    documents.stream().map(document -> UploadedDocumentResponse.from(document, aiDelivery)).toList(),
                    aiDelivery
            );
        }
    }

    public record UploadedDocumentResponse(
            UUID fileId,
            String role,
            String fileType,
            String format,
            String originalFilename,
            String storedPath,
            String extractedText,
            SubmissionStatus status,
                String failureReason,
                AiDocumentDeliveryService.DeliveryResult aiDelivery
    ) {
            private static UploadedDocumentResponse from(
                SubmittedDocument document,
                AiDocumentDeliveryService.DeliveryResult aiDelivery
            ) {
            return new UploadedDocumentResponse(
                    document.fileId(), document.role().name(), document.fileType().name(),
                    document.format().name(), document.originalFilename(), document.storedPath().value(),
                    document.extractedText(), document.status(), document.failureReason(), aiDelivery);
        }
    }
}
