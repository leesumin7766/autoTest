package com.autotest.test_management_service.application.testcase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TcPlanServiceTest {
    final ObjectMapper mapper = new ObjectMapper();

    ObjectNode page(int index, String url, String... labels) {
        var page = mapper.createObjectNode().put("pageIndex", index).put("url", url).put("menuKey", "key-" + index);
        var array = page.putArray("labels"); for (String label : labels) array.add(label);
        return page;
    }

    @Test void featureScreenIsTheDeepestMenuOfItsPathTheCrawlerClicked() {
        var pages = List.of(page(1, "/dashboard"), page(13, "/setting/profile", "대학/연구기관 월구독", "프로필 관리"),
            page(17, "/setting/billing", "대학/연구기관 월구독", "라이선스 정보"), page(18, "/setting/billing", "대학/연구기관 월구독", "토큰 충전"));
        var profile = mapper.createArrayNode().add("TOXFENCE").add("Settings").add("프로필 관리").add("프로필 정보 수정");
        assertEquals(13, TcPlanService.pick(pages, profile, null).path("pageIndex").asInt());
        var charge = mapper.createArrayNode().add("TOXFENCE").add("라이선스 관리").add("토큰 충전").add("추가 이용 횟수 충전 결제");
        assertEquals(18, TcPlanService.pick(pages, charge, mapper.createArrayNode()).path("pageIndex").asInt());
        assertEquals(17, TcPlanService.pick(pages, profile, mapper.createArrayNode().add("key-17")).path("pageIndex").asInt(), "a matched menu key wins");
        assertNull(TcPlanService.pick(pages, mapper.createArrayNode().add("TOXFENCE").add("없는 메뉴").add("기능"), null));
        assertNull(TcPlanService.pick(pages, mapper.createArrayNode().add("TOXFENCE").add("토큰 충전"), null), "the function name itself is not a menu");
    }

    ObjectNode item(boolean userDecided) {
        var item = mapper.createObjectNode().put("caseId", "c1").put("executionStatus", "PENDING").put("judgmentStatus", "PENDING");
        var tc = item.putObject("tc"); tc.putObject("executionPlan");
        if (userDecided) tc.putObject("executionDecision").put("mode", "AUTO");
        return item;
    }

    ObjectNode decision(String kind) {
        var d = mapper.createObjectNode().put("decision", kind).put("reason", "이유").put("evidence", "근거").put("check", "보이는지").put("model", "claude-opus-5-5");
        d.putArray("steps").add("수정 클릭"); d.putArray("missing").add("대조할 기대 데이터");
        return d;
    }

    @Test void planDecisionsShapeTheRunUnlessTheTesterDecided() {
        var manual = item(false); TcPlanService.apply(manual, decision("MANUAL"));
        assertEquals("MANUAL", manual.path("executionStatus").asText());
        var na = item(false); TcPlanService.apply(na, decision("NOT_APPLICABLE"));
        assertEquals("EXCLUDED", na.path("executionStatus").asText()); assertEquals("N/A", na.path("proposedResult").asText());
        assertTrue(na.path("result").isMissingNode(), "N/A is only proposed; a person confirms it");
        assertTrue(na.path("reason").asText().contains("근거"));
        var input = item(false); TcPlanService.apply(input, decision("NEEDS_INPUT"));
        assertEquals("NEEDS_CONTEXT", input.path("executionStatus").asText()); assertTrue(input.path("reason").asText().contains("대조할 기대 데이터"));
        var run = item(false); TcPlanService.apply(run, decision("EXECUTE"));
        assertEquals("PENDING", run.path("executionStatus").asText());
        assertEquals("수정 클릭", run.path("tc").path("executionPlan").path("testPlan").path("steps").get(0).asText());
        var decided = item(true); TcPlanService.apply(decided, decision("NOT_APPLICABLE"));
        assertEquals("PENDING", decided.path("executionStatus").asText(), "the tester's own choice wins");
        var blocked = item(false); blocked.put("executionStatus", "NEEDS_CONTEXT"); TcPlanService.apply(blocked, decision("MANUAL"));
        assertEquals("NEEDS_CONTEXT", blocked.path("executionStatus").asText());
        TcPlanService.apply(item(false), null);
    }
}
