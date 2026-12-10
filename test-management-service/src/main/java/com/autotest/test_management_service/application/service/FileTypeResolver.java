package com.autotest.test_management_service.application.service;

import com.autotest.test_management_service.domain.vo.SubmissionType;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;

@Component
public final class FileTypeResolver {

    private static final Set<String> PDF_MIMES = Set.of("application/pdf");
    private static final Set<String> EXCEL_MIMES = Set.of("application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    private static final Set<String> HWP_MIMES = Set.of("application/x-hwp", "application/haansofthwp", "application/vnd.hancom.hwp", "application/vnd.hancom.hwp.document", "application/hwp", "application/vnd.hancom.hwpx");
    private static final Set<String> TEXT_MIMES = Set.of("text/plain", "", "application/octet-stream");
    private static final Set<String> WORD_MIMES = Set.of("application/msword", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");

    public SubmissionType resolve(String originalFilename, String contentType) {
        Objects.requireNonNull(originalFilename, "originalFilename");
        int extensionSeparator = originalFilename.lastIndexOf('.');
        if (extensionSeparator < 0 || extensionSeparator == originalFilename.length() - 1) {
            throw new com.autotest.test_management_service.exception.TestManagementException(com.autotest.test_management_service.exception.TestManagementErrorCode.DOCUMENT_FORMAT_UNSUPPORTED);
        }
        String extension = originalFilename.substring(extensionSeparator + 1).toLowerCase(Locale.ROOT);
        String mime = contentType == null
            ? ""
            : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);

        if ("pdf".equals(extension) && PDF_MIMES.contains(mime)) {
            return SubmissionType.PDF;
        }
        if (("xls".equals(extension) || "xlsx".equals(extension)) && EXCEL_MIMES.contains(mime)) {
            return SubmissionType.EXCEL;
        }
        if (("hwp".equals(extension) || "hwpx".equals(extension)) && HWP_MIMES.contains(mime)) {
            return SubmissionType.HWP;
        }
        if (("doc".equals(extension) || "docx".equals(extension)) && WORD_MIMES.contains(mime)) {
            return SubmissionType.WORD;
        }
        // 텍스트 파일은 브라우저·OS 마다 MIME 을 다르게 붙이므로(text/plain, 비어 있음, octet-stream) 확장자로 정한다
        if ("txt".equals(extension) && TEXT_MIMES.contains(mime)) {
            return SubmissionType.TEXT;
        }

        throw new com.autotest.test_management_service.exception.TestManagementException(com.autotest.test_management_service.exception.TestManagementErrorCode.DOCUMENT_FORMAT_UNSUPPORTED);
    }
}