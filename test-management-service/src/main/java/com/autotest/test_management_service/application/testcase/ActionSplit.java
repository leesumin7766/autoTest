package com.autotest.test_management_service.application.testcase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.regex.Pattern;

/**
 * One TC row must check one action with one expected result, so a menu-tree function that joins actions
 * ("프로필 정보 조회 및 수정") becomes one feature per action. Joined objects ("약관 및 정책 문서 조회") stay one feature:
 * every joined part must end in an action word for a split. Later actions depend on the first one (수정 needs 조회),
 * so their TCs carry the first action's feature as a prerequisite. The menu tree itself is not changed.
 */
final class ActionSplit {
    static final String VERSION = "action-split-v1";
    /** Action words a part may end with. "확인" is left out: "조회 및 확인" is one check. */
    private static final Set<String> ACTIONS = Set.of("조회", "검색", "필터링", "필터", "정렬", "수정", "변경", "편집", "등록", "생성", "추가",
        "삭제", "제거", "다운로드", "재다운로드", "업로드", "내보내기", "가져오기", "신청", "실행", "저장", "출력", "인쇄", "공유", "복사",
        "결제", "충전", "설정", "승인", "반려", "취소", "입력", "탐색", "이동");
    private static final Pattern JOIN = Pattern.compile("\\s*(?:\\s및\\s|·|,)\\s*");

    private ActionSplit() {}

    /** Action names in order, or a single element when the name is one action. */
    static List<String> actions(String name) {
        String text = name == null ? "" : name.strip();
        String[] parts = JOIN.split(text);
        if (parts.length < 2) return List.of(text);
        var verbs = new LinkedHashSet<String>();
        for (String part : parts) {
            String verb = last(part);
            if (!ACTIONS.contains(verb)) return List.of(text);
            verbs.add(verb);
        }
        if (verbs.size() != parts.length) return List.of(text);
        String first = parts[0].strip(), object = first.substring(0, first.length() - last(first).length()).strip();
        var names = new ArrayList<String>();
        names.add(first);
        for (int i = 1; i < parts.length; i++) {
            String part = parts[i].strip();
            names.add(part.equals(last(part)) && !object.isEmpty() ? object + " " + part : part);
        }
        return names;
    }

    /** The features to generate TCs from, in order. A joined feature becomes one feature per action. */
    static List<JsonNode> expand(ObjectMapper mapper, JsonNode features) {
        var out = new ArrayList<JsonNode>();
        for (JsonNode feature : features) {
            String name = feature.path("functionName").asText();
            var names = actions(name);
            if (names.size() < 2) { out.add(feature); continue; }
            String id = feature.path("featureId").asText(), firstId = null;
            for (int i = 0; i < names.size(); i++) {
                ObjectNode part = feature.deepCopy();
                String partId = id + "#" + (i + 1);
                part.put("featureId", partId).put("functionName", names.get(i));
                var path = mapper.createArrayNode();
                var original = feature.path("featurePath");
                for (int j = 0; j < original.size(); j++)
                    path.add(j == original.size() - 1 && original.get(j).asText().equals(name) ? names.get(i) : original.get(j).asText());
                if (path.isEmpty() || !path.get(path.size() - 1).asText().equals(names.get(i))) path.add(names.get(i));
                part.set("featurePath", path);
                // An explicit CRUD type came from the joined name; each action is classified again on its own name.
                if ("CRUD".equals(feature.path("featureType").asText()) || "주요기능".equals(feature.path("featureType").asText())) part.remove("featureType");
                part.putObject("splitFrom").put("featureId", id).put("functionName", name).put("action", i + 1).put("actions", names.size()).put("version", VERSION);
                if (firstId != null) part.put("dependsOnFeatureId", firstId);
                else firstId = partId;
                out.add(part);
            }
        }
        return out;
    }

    private static String last(String part) {
        String[] words = part.strip().split("\\s+");
        return words[words.length - 1];
    }
}
