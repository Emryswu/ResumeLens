package com.arthur.jdragresume.exception;

import org.springframework.http.HttpStatus;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Canonical business error codes and the HTTP status each one maps to.
 */
public enum ErrorCode {
    BUSINESS_ERROR(HttpStatus.BAD_REQUEST),
    VALIDATION_ERROR(HttpStatus.BAD_REQUEST),
    INVALID_ARGUMENTS(HttpStatus.BAD_REQUEST),
    INVALID_PAGE(HttpStatus.BAD_REQUEST),
    INVALID_PAGE_SIZE(HttpStatus.BAD_REQUEST),
    PAGE_OUT_OF_RANGE(HttpStatus.BAD_REQUEST),
    INVALID_USERNAME(HttpStatus.BAD_REQUEST),
    USERNAME_IMMUTABLE(HttpStatus.BAD_REQUEST),
    CURRENT_PASSWORD_INVALID(HttpStatus.BAD_REQUEST),
    EMPTY_FILE(HttpStatus.BAD_REQUEST),
    UNSUPPORTED_FILE_TYPE(HttpStatus.BAD_REQUEST),
    MISSING_FILE_EXTENSION(HttpStatus.BAD_REQUEST),
    RESUME_NOT_FOUND(HttpStatus.BAD_REQUEST),
    RESUME_TEXT_EMPTY(HttpStatus.BAD_REQUEST),
    RESUME_TEXT_TOO_LONG(HttpStatus.BAD_REQUEST),
    RESUME_PARSE_FAILED(HttpStatus.BAD_REQUEST),
    RESUME_PARSE_LOW_QUALITY(HttpStatus.BAD_REQUEST),
    RESUME_QUOTA_EXCEEDED(HttpStatus.BAD_REQUEST),
    RESUME_STORAGE_QUOTA_EXCEEDED(HttpStatus.BAD_REQUEST),
    JOB_DESCRIPTION_QUOTA_EXCEEDED(HttpStatus.BAD_REQUEST),
    JOB_PREFERENCES_INVALID(HttpStatus.BAD_REQUEST),
    TOOL_RESULT_TOO_LARGE(HttpStatus.BAD_REQUEST),
    AGENT_INVALID_INPUT(HttpStatus.BAD_REQUEST),
    AGENT_PLAN_INVALID(HttpStatus.BAD_REQUEST),
    AGENT_FINAL_ANSWER_INVALID(HttpStatus.BAD_REQUEST),
    AGENT_TIMEOUT(HttpStatus.BAD_REQUEST),
    AGENT_SUMMARY_INVALID(HttpStatus.BAD_REQUEST),
    AGENT_TRANSCRIPT_TOO_LARGE(HttpStatus.BAD_REQUEST),
    AGENT_CONFIRMATION_PENDING(HttpStatus.BAD_REQUEST),
    AGENT_TRANSCRIPT_INVALID(HttpStatus.BAD_REQUEST),
    AGENT_CONVERSATION_REQUIRED(HttpStatus.BAD_REQUEST),
    JOB_SEARCH_BUDGET(HttpStatus.BAD_REQUEST),
    BROWSER_REPORT_INVALID(HttpStatus.BAD_REQUEST),
    PATCHRIGHT_UNAVAILABLE(HttpStatus.BAD_REQUEST),
    PATCHRIGHT_REPORT_INVALID(HttpStatus.BAD_REQUEST),
    PATCHRIGHT_TIMEOUT(HttpStatus.BAD_REQUEST),
    PATCHRIGHT_INTERRUPTED(HttpStatus.BAD_REQUEST),
    BOSS_DETAIL_UNAVAILABLE(HttpStatus.BAD_REQUEST),
    BOSS_DETAIL_INVALID(HttpStatus.BAD_REQUEST),

    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE),

    UNAUTHORIZED(HttpStatus.UNAUTHORIZED),
    REFRESH_TOKEN_INVALID(HttpStatus.UNAUTHORIZED),
    REFRESH_TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED),
    REFRESH_TOKEN_REUSED(HttpStatus.UNAUTHORIZED),

    COLLECT_TICKET_INVALID(HttpStatus.FORBIDDEN),
    CROSS_SITE_REQUEST_BLOCKED(HttpStatus.FORBIDDEN),

    AUTH_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    ANALYSIS_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    ANALYSIS_TOO_MANY_PENDING(HttpStatus.TOO_MANY_REQUESTS),
    AGENT_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),

    // ACCOUNT_CONFLICT 必须与 DataIntegrityViolationException 同为 409：
    // 串行注册被应用层查重拦下、并发注册被唯一约束拦下，是同一件事的两条路径。
    // ANALYSIS_DELETE_PENDING 同理：请求本身合法，但与当前资源状态冲突。
    ANALYSIS_ALREADY_PENDING(HttpStatus.CONFLICT),
    ANALYSIS_DELETE_PENDING(HttpStatus.CONFLICT),
    ACCOUNT_CONFLICT(HttpStatus.CONFLICT),
    SEMANTIC_EMBEDDING_STALE(HttpStatus.CONFLICT),
    AGENT_CONVERSATION_BUSY(HttpStatus.CONFLICT),
    AGENT_RUN_EXPIRED(HttpStatus.CONFLICT),
    AGENT_APPROVAL_MISMATCH(HttpStatus.CONFLICT),

    AI_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT),

    // 队列满是服务端暂时容纳不下，客户端应当稍后重试；落到 400 会与
    // "please retry later" 的提示自相矛盾，也让重试与熔断策略失去依据。
    AI_NOT_CONFIGURED(HttpStatus.SERVICE_UNAVAILABLE),
    AI_RATE_LIMITED(HttpStatus.SERVICE_UNAVAILABLE),
    AI_SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    RAG_EMBEDDING_FAILED(HttpStatus.SERVICE_UNAVAILABLE),
    SEMANTIC_EMBEDDING_FAILED(HttpStatus.SERVICE_UNAVAILABLE),
    RAG_RETRIEVAL_FAILED(HttpStatus.SERVICE_UNAVAILABLE),
    ANALYSIS_QUEUE_FULL(HttpStatus.SERVICE_UNAVAILABLE),
    AGENT_BUSY(HttpStatus.SERVICE_UNAVAILABLE),

    // 落盘失败是服务端故障，不是请求有问题
    FILE_SAVE_FAILED(HttpStatus.INTERNAL_SERVER_ERROR),

    AI_AUTH_FAILED(HttpStatus.BAD_GATEWAY),
    AI_BALANCE_INSUFFICIENT(HttpStatus.BAD_GATEWAY),
    AI_REQUEST_FAILED(HttpStatus.BAD_GATEWAY),
    AI_REQUEST_ERROR(HttpStatus.BAD_GATEWAY),
    AI_REQUEST_INTERRUPTED(HttpStatus.BAD_GATEWAY),
    AI_RESPONSE_EMPTY(HttpStatus.BAD_GATEWAY),
    AI_RESPONSE_PARSE_FAILED(HttpStatus.BAD_GATEWAY),
    AI_RESPONSE_CITATION_INVALID(HttpStatus.BAD_GATEWAY);

    private static final Map<String, ErrorCode> BY_CODE = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(ErrorCode::name, Function.identity()));

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    public static Optional<ErrorCode> find(String code) {
        return code == null ? Optional.empty() : Optional.ofNullable(BY_CODE.get(code));
    }

    public static HttpStatus statusFor(String code) {
        return find(code).map(ErrorCode::status).orElse(HttpStatus.BAD_REQUEST);
    }
}
