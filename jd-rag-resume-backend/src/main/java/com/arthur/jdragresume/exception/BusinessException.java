package com.arthur.jdragresume.exception;

import org.springframework.http.HttpStatus;

public class BusinessException extends RuntimeException {
    public static final String DEFAULT_CODE = ErrorCode.BUSINESS_ERROR.name();

    private final String code;
    private final ErrorCode errorCode;

    public BusinessException(String code, String message) {
        super(message);
        this.code = normalizeCode(code);
        this.errorCode = ErrorCode.find(this.code).orElse(null);
    }

    public BusinessException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = normalizeCode(code);
        this.errorCode = ErrorCode.find(this.code).orElse(null);
    }

    public BusinessException(ErrorCode errorCode, String message) {
        super(message);
        ErrorCode resolved = errorCode == null ? ErrorCode.BUSINESS_ERROR : errorCode;
        this.errorCode = resolved;
        this.code = resolved.name();
    }

    public BusinessException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        ErrorCode resolved = errorCode == null ? ErrorCode.BUSINESS_ERROR : errorCode;
        this.errorCode = resolved;
        this.code = resolved.name();
    }

    private static String normalizeCode(String code) {
        return (code == null || code.isBlank()) ? DEFAULT_CODE : code;
    }

    public String getCode() {
        return code;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public HttpStatus status() {
        return errorCode != null ? errorCode.status() : ErrorCode.statusFor(getCode());
    }
}
