package com.autotest.common_lib.exception;

import java.util.Map;
import java.util.Objects;

public class CommonException extends RuntimeException {
    private final BaseErrorCode errorCode;
    private final Map<String,Object> details;
    public CommonException(BaseErrorCode errorCode) { this(errorCode,(Throwable)null); }
    public CommonException(BaseErrorCode errorCode, Throwable cause) { this(errorCode,cause,null); }
    /** details 는 응답 본문에 그대로 나가므로 사용자에게 보여도 되는 값만 넣는다 */
    public CommonException(BaseErrorCode errorCode, Throwable cause, Map<String,Object> details) {
        super(Objects.requireNonNull(errorCode).getMessage(),cause);this.errorCode=errorCode;this.details=details;
    }
    public BaseErrorCode getErrorCode() { return errorCode; }
    public Map<String,Object> getDetails() { return details; }
}
