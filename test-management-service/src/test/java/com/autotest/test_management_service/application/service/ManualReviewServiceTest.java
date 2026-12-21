package com.autotest.test_management_service.application.service;

import com.autotest.test_management_service.domain.submission.*;
import com.autotest.test_management_service.domain.vo.MemberId;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManualReviewServiceTest {
    @Test void anotherMembersSubmissionCannotReadReviewHistory() {
        var id = UUID.randomUUID();
        var repository = mock(SubmissionRepository.class);
        var submission = mock(Submission.class);
        when(repository.findById(SubmissionId.of(id))).thenReturn(Optional.of(submission));
        when(submission.memberId()).thenReturn(new MemberId(2L));
        var jdbc = mock(JdbcTemplate.class);
        var service = new ManualReviewService(jdbc, new ObjectMapper(), repository,
            mock(SubmissionPersistenceService.class), mock(PlatformTransactionManager.class),
            mock(com.autotest.test_management_service.application.testcase.FunctionalMenuService.class),
            mock(com.autotest.test_management_service.application.testcase.TestExecutionService.class),
            "http://localhost:8007", "test-token", 300000);
        assertThrows(com.autotest.common_lib.exception.CommonException.class, () -> service.get(id, 1, null));
        verifyNoInteractions(jdbc);
        service.close();
    }

    /** 같은 글자는 항상 같은 블록을 만든다. 블록 번호는 M-n / P-n 이다 */
    @Test void blocksAreDeterministicAndNumberedPerDocumentRole() {
        String manual = "첫 번째 문단은 충분히 길어서 한 블록이 됩니다. 두 번째 문장입니다.\n\n짧음\n다음 줄은 짧은 줄과 합쳐집니다 길이가 충분합니다.\n\n세 번째 문단.";
        var targets = List.of(
            new ManualReviewService.Doc(SubmissionType.MANUAL, UUID.randomUUID(), "m.docx", manual),
            new ManualReviewService.Doc(SubmissionType.PRODUCT_DESCRIPTION, UUID.randomUUID(), "p.xlsx", "제품 설명 한 줄입니다. 이것은 길이가 20자를 넘는 줄입니다."));
        var first = ManualReviewService.blocks(targets);
        var second = ManualReviewService.blocks(targets);
        assertEquals(first, second);
        assertEquals("M-1", first.get(0).blockId());
        assertEquals("MANUAL", first.get(0).role());
        assertTrue(first.stream().anyMatch(b -> b.blockId().equals("M-2")));
        var product = first.stream().filter(b -> b.role().equals("PRODUCT_DESCRIPTION")).findFirst().orElseThrow();
        assertEquals("P-1", product.blockId());
        // 짧은 줄은 다음 줄과 합쳐져 블록 안에 같이 있다
        assertTrue(first.stream().anyMatch(b -> b.text().startsWith("짧음 다음 줄은")));
    }

    /** 한 블록은 1000자를 넘지 않고, 긴 문단은 문장 경계 근처에서 나뉜다 */
    @Test void longParagraphsAreSplitWithinTheBlockLimit() {
        String longText = "가나다라마바사아자차카타파하 문장입니다. ".repeat(200);
        var parts = ManualReviewService.splitLong(longText);
        assertTrue(parts.size() > 1);
        assertTrue(parts.stream().allMatch(p -> p.length() <= ManualReviewService.BLOCK_MAX));
        assertEquals(ManualReviewService.splitLong(longText), parts);
    }

    /** 줄이 많은 문단(표·엑셀)은 줄마다 블록을 만들지 않고 1000자 블록으로 채운다. 3000줄 문단도 블록 수 상한(5000)에 한참 못 미친다 */
    @Test void manyLinesArePackedIntoBlocksUpToTheLimit() {
        String sheet = String.join("\n", java.util.Collections.nCopies(3000, "항목 이름 | 값 | 비고 열 내용입니다"));
        var blocks = ManualReviewService.textBlocks(sheet);
        assertTrue(blocks.size() < 200, "blocks=" + blocks.size());
        assertTrue(blocks.stream().allMatch(b -> b.length() <= ManualReviewService.BLOCK_MAX));
        assertEquals(String.join(" ", java.util.Collections.nCopies(3000, "항목 이름 | 값 | 비고 열 내용입니다")), String.join(" ", blocks));
    }

    /** 입력 지문: 참고 자료·검토 대상의 글자가 바뀌면 지문도 바뀐다(stale 판단 근거) */
    @Test void inputDigestChangesWhenAnyDocumentTextChanges() {
        var id = UUID.randomUUID();
        var refId = UUID.randomUUID();
        var refs = List.of(new ManualReviewService.Doc(SubmissionType.FUNCTION_LIST, refId, "f.pdf", "기능 목록"));
        var targets = List.of(new ManualReviewService.Doc(SubmissionType.MANUAL, id, "m.docx", "본문 A"));
        String before = ManualReviewService.digest(refs, targets);
        var changed = List.of(new ManualReviewService.Doc(SubmissionType.MANUAL, id, "m.docx", "본문 B"));
        assertNotEquals(before, ManualReviewService.digest(refs, changed));
        assertEquals(before, ManualReviewService.digest(refs, targets));
    }

    @Test
    void twoManualsGetBlockIdsThatDoNotRepeat() {
        var targets = List.of(
            new ManualReviewService.Doc(SubmissionType.MANUAL, UUID.randomUUID(), "user.pdf", "사용자 매뉴얼 첫 문단입니다.\n\n두 번째 문단입니다."),
            new ManualReviewService.Doc(SubmissionType.MANUAL, UUID.randomUUID(), "admin.pdf", "관리자 매뉴얼 문단입니다."));
        var ids = ManualReviewService.blocks(targets).stream().map(ManualReviewService.Block::blockId).toList();
        org.junit.jupiter.api.Assertions.assertEquals(ids.size(), new java.util.HashSet<>(ids).size());
        org.junit.jupiter.api.Assertions.assertEquals("M-1", ids.getFirst());
    }

    @Test
    void candidatesNameTheManualFileAndPageWithoutChangingTheirId() throws Exception {
        // 두 번째 파일(관리자 매뉴얼)의 둘째 쪽 블록: 근거와 결함 대상에 "파일 이름 n쪽" 이 붙는다
        String admin = "관리자 매뉴얼 개요입니다.\n\n사용자 관리 메뉴에서\n계정을 추가합니다.";
        var targets = List.of(
            new ManualReviewService.Doc(SubmissionType.MANUAL, UUID.randomUUID(), "user.pdf", "사용자 매뉴얼 첫 문단입니다."),
            new ManualReviewService.Doc(SubmissionType.MANUAL, UUID.randomUUID(), "admin.pdf", admin, List.of(0, admin.indexOf("사용자 관리"))));
        var where = ManualReviewService.locations(targets);
        assertEquals("admin.pdf", where.get("MANUAL|M-3").filename());
        assertEquals(2, where.get("MANUAL|M-3").page());
        assertEquals(1, where.get("MANUAL|M-2").page());
        assertNull(where.get("MANUAL|M-1").page());

        var mapper = new ObjectMapper();
        var candidate = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree("""
            {"id":"c-1","matchKey":"k","targets":["[사용자취급설명서 M-3]","[프로그램>사용자 관리]"],
             "evidence":{"document":[{"role":"MANUAL","blockId":"M-3","quote":"계정을 추가합니다."},
                                     {"role":"MANUAL","blockId":null,"quote":"사용자 매뉴얼 첫 문단"}]}}""");
        ManualReviewService.locate(candidate, where, targets);
        assertEquals(List.of("c-1", "k"), List.of(candidate.path("id").asText(), candidate.path("matchKey").asText()));
        assertEquals("[사용자취급설명서 M-3 · admin.pdf 2쪽]", candidate.path("targets").get(0).asText());
        assertEquals("[프로그램>사용자 관리]", candidate.path("targets").get(1).asText());
        var evidence = candidate.path("evidence").path("document");
        assertEquals(List.of("admin.pdf", 2), List.of(evidence.get(0).path("filename").asText(), evidence.get(0).path("filePage").asInt()));
        // 다른 파일 인용(매뉴얼 간 불일치의 반대쪽)도 어느 파일인지 붙는다
        assertEquals("user.pdf", evidence.get(1).path("filename").asText());
        assertFalse(evidence.get(1).has("filePage"));
    }
}
