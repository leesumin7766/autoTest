package com.autotest.test_management_service.application.crawler;

import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;

import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 세션 로그인(login_method SSO)의 비밀값. SSO·2단계 인증·보안 문자처럼 자동 로그인이 안 되는 제품을 위해
 * 요청 헤더(Cookie·Authorization 등)와 브라우저 세션(Playwright storageState: cookies·origins)을 그대로 쓴다.
 * 비밀번호와 같은 열(password_ciphertext)에 암호화해 저장한다.
 *
 * 형식: {"headers":{"Name":"value"},"cookies":[...],"origins":[...]} . {"capture":true} 는 "원격 PC에서 직접 로그인해 새로 받기" 요청이다.
 */
public final class SessionSecret {
    static final int MAX_CHARS = 1_000_000;
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}");
    private SessionSecret() { }

    /** 화면에서 받은 값. capture 요청이면 true */
    static boolean captureRequest(ObjectMapper mapper, String value) {
        if (value == null || value.isBlank()) return false;
        try { return mapper.readTree(value).path("capture").asBoolean(false); }
        catch (Exception invalid) { return false; }
    }

    /** 검사 후 정리한 JSON 문자열. 헤더도 세션도 없으면 오류 */
    static String normalize(ObjectMapper mapper, String value) {
        if (value == null || value.length() > MAX_CHARS) throw invalid("세션 정보가 비었거나 너무 큽니다(최대 1MB).");
        JsonNode source;
        try { source = mapper.readTree(value); } catch (Exception bad) { throw invalid("세션 정보(JSON)를 읽을 수 없습니다."); }
        if (source == null || !source.isObject()) throw invalid("세션 정보(JSON)를 읽을 수 없습니다.");
        ObjectNode clean = mapper.createObjectNode();
        ObjectNode headers = clean.putObject("headers");
        JsonNode incoming = source.path("headers");
        if (!incoming.isMissingNode() && !incoming.isObject()) throw invalid("headers 는 이름:값 객체여야 합니다.");
        int count = 0;
        for (Iterator<Map.Entry<String, JsonNode>> it = incoming.fields(); it.hasNext();) {
            var entry = it.next();
            String name = entry.getKey().trim(), text = entry.getValue().asText("");
            if (!HEADER_NAME.matcher(name).matches() || text.contains("\r") || text.contains("\n") || text.length() > 16_000)
                throw invalid("요청 헤더 이름이나 값이 올바르지 않습니다: " + name.substring(0, Math.min(40, name.length())));
            if (name.equalsIgnoreCase("host") || name.equalsIgnoreCase("content-length")) continue;
            if (++count > 50) throw invalid("요청 헤더는 50개까지 넣을 수 있습니다.");
            headers.put(name, text);
        }
        JsonNode cookies = source.path("cookies"), origins = source.path("origins");
        if ((!cookies.isMissingNode() && !cookies.isArray()) || (!origins.isMissingNode() && !origins.isArray()) || cookies.size() > 1000 || origins.size() > 50)
            throw invalid("브라우저 세션 형식(cookies·origins 배열)을 확인해 주세요.");
        for (JsonNode cookie : cookies)
            if (!cookie.path("name").isTextual() || !cookie.path("value").isTextual() || !cookie.path("domain").isTextual())
                throw invalid("쿠키에는 name·value·domain 이 있어야 합니다.");
        if (cookies.size() > 0) clean.set("cookies", cookies);
        if (origins.size() > 0) clean.set("origins", origins);
        if (headers.isEmpty() && cookies.isEmpty() && origins.isEmpty()) throw invalid("요청 헤더나 브라우저 세션을 하나 이상 넣어 주세요.");
        return clean.toString();
    }

    private static ProductDescriptionException invalid(String message) {
        return new ProductDescriptionException(HttpStatus.BAD_REQUEST, "PLAYWRIGHT_SESSION_INVALID", message);
    }
}
