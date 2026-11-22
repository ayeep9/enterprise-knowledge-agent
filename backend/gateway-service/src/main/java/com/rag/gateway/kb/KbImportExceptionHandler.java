package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.ErrorCode;
import com.rag.kb.pipeline.KbAccessDeniedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * ============================================================================
 * 导入异常处理 KbImportExceptionHandler（P17）
 * ----------------------------------------------------------------------------
 * 全局 GlobalExceptionHandler 会把 BizException 翻成 HTTP 200 + 业务码，
 * 但门禁④要求越权访问返回 403，故此处单独接管 KbAccessDeniedException。
 * ============================================================================
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class KbImportExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(KbImportExceptionHandler.class);

    /**
     * 越权访问 → 403。
     *
     * @param e 越权异常
     * @return 403 + ApiResponse
     */
    @ExceptionHandler(KbAccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleDenied(KbAccessDeniedException e) {
        log.warn("[KbImport] 越权访问: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.fail(ErrorCode.FORBIDDEN.getCode(), e.getMessage()));
    }
}
