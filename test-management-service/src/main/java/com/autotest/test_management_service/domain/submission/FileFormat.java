package com.autotest.test_management_service.domain.submission;

import java.util.Locale;

public enum FileFormat {
    PDF,
    DOC,
    DOCX,
    HWP,
    HWPX,
    XLSX,
    XLS,
    TXT;

    public static FileFormat fromExtension(String extension) {
        if (extension == null || extension.isBlank()) {
            throw new IllegalArgumentException("File extension must not be blank");
        }

        String normalizedExtension = extension.trim();
        if (normalizedExtension.startsWith(".")) {
            normalizedExtension = normalizedExtension.substring(1);
        }

        return switch (normalizedExtension.toUpperCase(Locale.ROOT)) {
            case "PDF" -> PDF;
            case "DOC" -> DOC;
            case "DOCX" -> DOCX;
            case "HWP" -> HWP;
            case "HWPX" -> HWPX;
            case "XLSX" -> XLSX;
            case "XLS" -> XLS;
            case "TXT" -> TXT;
            default -> throw new IllegalArgumentException("Unsupported file extension: " + extension);
        };
    }
}