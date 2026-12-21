package com.autotest.test_management_service.application.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.autotest.test_management_service.domain.submission.SubmissionStatus;
import com.autotest.test_management_service.domain.submission.SubmissionType;
import com.autotest.test_management_service.domain.submission.SubmittedDocument;

/**
 * 같은 역할의 파일 여러 개(예: 사용자용·관리자용 매뉴얼)를 AI 검증·메뉴 트리·TC 생성에 넘길 한 문서로 묶는다.
 * 파일이 하나뿐인 역할은 그대로 둬서 기존 문서 세트의 검증 기록(DocumentDigest)이 바뀌지 않는다.
 * 묶은 문서는 첫 파일의 ID·경로·형식을 쓰고, 본문은 파일마다 "[파일 i/n: 이름]" 머리글을 붙여 업로드 순서대로 잇는다.
 */
public final class RoleDocuments {
    private RoleDocuments() {
    }

    public static List<SubmittedDocument> combine(List<SubmittedDocument> documents) {
        Map<SubmissionType, List<SubmittedDocument>> byRole = new LinkedHashMap<>();
        for (SubmittedDocument document : documents) {
            byRole.computeIfAbsent(document.role(), role -> new ArrayList<>()).add(document);
        }
        List<SubmittedDocument> combined = new ArrayList<>();
        for (List<SubmittedDocument> files : byRole.values()) {
            combined.add(files.size() == 1 ? files.getFirst() : merge(files));
        }
        return List.copyOf(combined);
    }

    public static String header(int index, int total, String filename) {
        return "[파일 " + index + "/" + total + ": " + (filename == null || filename.isBlank() ? "이름 없음" : filename) + "]";
    }

    private static SubmittedDocument merge(List<SubmittedDocument> files) {
        SubmittedDocument first = files.getFirst();
        boolean failed = files.stream().anyMatch(file -> file.status() == SubmissionStatus.FAILED);
        boolean ready = files.stream().allMatch(RoleDocuments::readable);
        SubmissionStatus status = failed ? SubmissionStatus.FAILED : ready ? SubmissionStatus.PARSED : SubmissionStatus.UPLOADED;
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < files.size(); index++) {
            SubmittedDocument file = files.get(index);
            if (index > 0) text.append("\n\n");
            text.append(header(index + 1, files.size(), file.originalFilename())).append('\n')
                    .append(file.extractedText() == null ? "" : file.extractedText());
        }
        String failureReason = files.stream().map(SubmittedDocument::failureReason)
                .filter(Objects::nonNull).filter(reason -> !reason.isBlank()).findFirst().orElse(null);
        return new SubmittedDocument(first.fileId(), first.submissionId(), first.role(), first.fileType(), first.format(),
                first.originalFilename() + " 외 " + (files.size() - 1) + "개", first.mimeType(), first.storedPath(),
                ready ? text.toString() : "", status, failureReason, first.uploadedAt());
    }

    static boolean readable(SubmittedDocument document) {
        return document.status() == SubmissionStatus.PARSED
                && document.extractedText() != null && !document.extractedText().isBlank();
    }
}
