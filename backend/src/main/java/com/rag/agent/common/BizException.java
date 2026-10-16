package com.rag.agent.common;

import lombok.Getter;

/**
 * ============================================================================
 * 业务异常 BizException（受检非运行时统一业务异常）
 * ----------------------------------------------------------------------------
 * 职责：
 *   业务流程中主动抛出的可预期异常（文档不存在、无权限、上游服务失败等），
 *   由全局异常处理器翻译为 {@link ApiResponse}。
 *
 * 生产注意事项（Prod）：
 *   - 演示代码（Demo）：异常直接带 message 返回前端；
 *   - 生产推荐写法：错误码标准化 + 日志记录 stacktrace + traceId 透传，
 *     对外 message 脱敏。
 */
@Getter
public class BizException extends RuntimeException {

    /** 关联错误码 */
    private final ErrorCode errorCode;

    /**
     * 按错误码构造异常。
     *
     * @param errorCode 预定义错误码枚举
     */
    public BizException(ErrorCode errorCode) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
    }

    /**
     * 按错误码 + 自定义 detail 构造异常（用于拼上下文，如「文档 docId=123 不存在」）。
     *
     * @param errorCode 预定义错误码枚举
     * @param detail    补充描述
     */
    public BizException(ErrorCode errorCode, String detail) {
        super(errorCode.getMessage() + ": " + detail);
        this.errorCode = errorCode;
    }
}
