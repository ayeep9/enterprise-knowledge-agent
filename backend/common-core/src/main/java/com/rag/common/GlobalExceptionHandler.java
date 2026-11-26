package com.rag.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * ============================================================================
 * 全局异常处理器
 * ----------------------------------------------------------------------------
 * 职责：把 {@link BizException} 与兜底异常翻译为统一 {@link ApiResponse} 结构。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 业务异常 → 对应错误码。
     *
     * @param e 业务异常
     * @return 统一响应（HTTP 200，业务码非 0；契约风格）
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResponse<Void>> handleBiz(BizException e) {
        log.warn("[BizException] code={}, msg={}", e.getErrorCode().getCode(), e.getMessage());
        // P30：租户越权/停用按 HTTP 403 返回，便于网关/前端按状态码统一拦截；
        // 其余业务异常保持既有契约（HTTP 200 + 业务码）。
        if (e.getErrorCode() == ErrorCode.TENANT_FORBIDDEN
                || e.getErrorCode() == ErrorCode.TENANT_DISABLED) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.fail(e.getErrorCode().getCode(), e.getMessage()));
        }
        return ResponseEntity.ok(ApiResponse.fail(e.getErrorCode().getCode(), e.getMessage()));
    }

    /**
     * 上传文件超限。
     *
     * @param e 超限异常
     * @return 400 响应
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleUploadSize(MaxUploadSizeExceededException e) {
        return ResponseEntity.ok(ApiResponse.fail(ErrorCode.BAD_REQUEST.getCode(),
                "上传文件超过大小限制(50MB)"));
    }

    /**
     * 兜底未捕获异常。
     *
     * @param e 未知异常
     * @return 9999 响应
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleOther(Exception e) {
        log.error("[UncaughtException]", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.fail(ErrorCode.INTERNAL_ERROR));
    }
}
