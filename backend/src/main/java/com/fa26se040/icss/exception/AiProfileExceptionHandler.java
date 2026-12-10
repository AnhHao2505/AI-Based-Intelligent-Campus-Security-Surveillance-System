package com.fa26se040.icss.exception;

import com.fa26se040.icss.dto.common.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Handler riêng cho AiProfileException (không sửa GlobalExceptionHandler, theo mẫu IncidentPolicyExceptionHandler). */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AiProfileExceptionHandler {

    @ExceptionHandler(AiProfileException.class)
    public ResponseEntity<ApiResponse<Object>> handleAiProfileException(AiProfileException ex) {
        ApiResponse<Object> body = ex.getData() != null && !ex.getData().isEmpty()
                ? ApiResponse.error(ex.getStatus().value(), ex.getErrorCode(), ex.getMessage(), ex.getData())
                : ApiResponse.error(ex.getStatus().value(), ex.getErrorCode(), ex.getMessage());
        return ResponseEntity.status(ex.getStatus()).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
