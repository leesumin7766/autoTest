package com.autotest.common_lib.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

/**
 * details 는 화면이 다음 행동을 안내하는 데 필요한 안전한 값만 담는다(예: 작업을 막고 있는 다른 작업의 상태).
 * 없으면 응답에서 빠지므로 기존 응답 형식과 같다.
 */
public record ErrorResponse(String code, String message, String traceId,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> details) {
    public static ErrorResponse of(BaseErrorCode code,String traceId) {
        return of(code,traceId,null);
    }
    public static ErrorResponse of(BaseErrorCode code,String traceId,Map<String,Object> details) {
        return new ErrorResponse(code.getCode(),code.getMessage(),traceId,details==null||details.isEmpty()?null:java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(details)));
    }
}
