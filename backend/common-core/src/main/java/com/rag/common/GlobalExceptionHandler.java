package com.rag.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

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
                || e.getErrorCode() == ErrorCode.TENANT_DISABLED
                || e.getErrorCode() == ErrorCode.SLO_REPLAY_BLOCKED) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.fail(e.getErrorCode().getCode(), e.getMessage()));
        }
        // P31：SLO 限流/优先级拒绝/热点旁路/隔离池超时按 429/504 返回，便于压测与前端退避
        if (e.getErrorCode() == ErrorCode.SLO_PRIORITY_REJECTED
                || e.getErrorCode() == ErrorCode.SLO_QPS_EXCEEDED
                || e.getErrorCode() == ErrorCode.SLO_HOTKEY_REJECTED) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ApiResponse.fail(e.getErrorCode().getCode(), e.getMessage()));
        }
        if (e.getErrorCode() == ErrorCode.SLO_TIMEOUT) {
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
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
     * P29/D9：静态资源/路由不存在 → 404（原兜底逻辑返回 500）。
     *
     * @param e 资源不存在异常
     * @return 404 统一响应
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResource(NoResourceFoundException e) {
        log.warn("[NoResourceFound] path={}", e.getResourcePath());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.fail(ErrorCode.RESOURCE_NOT_FOUND.getCode(), ErrorCode.RESOURCE_NOT_FOUND.getMessage()));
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
