package com.arthur.jdragresume.exception;

public class BusinessException extends RuntimeException {
    public static final String DEFAULT_CODE = "BUSINESS_ERROR";

    private final String code;

    public BusinessException(String code, String message) {
        super(message);
        this.code = normalizeCode(code);
    }

    public BusinessException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = normalizeCode(code);
    }

    private static String normalizeCode(String code) {
        return (code == null || code.isBlank()) ? DEFAULT_CODE : code;
    }

    public String getCode() {
        return code;
    }
}
