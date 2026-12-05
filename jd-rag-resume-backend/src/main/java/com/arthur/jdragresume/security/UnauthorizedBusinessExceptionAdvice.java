package com.arthur.jdragresume.security;

import com.arthur.jdragresume.common.ApiResponse;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.GlobalExceptionHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps {@link BusinessException} with code {@code UNAUTHORIZED} to HTTP 401 without modifying
 * {@link GlobalExceptionHandler} while concurrent PR #161 is open.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class UnauthorizedBusinessExceptionAdvice {
    private final GlobalExceptionHandler fallback;

    public UnauthorizedBusinessExceptionAdvice(ObjectProvider<GlobalExceptionHandler> globalHandler) {
        this.fallback = globalHandler.getIfAvailable(GlobalExceptionHandler::new);
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException ex) {
        if ("UNAUTHORIZED".equals(ex.getCode())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error(ex.getCode(), ex.getMessage()));
        }
        return fallback.handleBusiness(ex);
    }
}
