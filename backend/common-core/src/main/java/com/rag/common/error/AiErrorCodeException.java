package com.rag.common.error;

/**
 * ============================================================================
 * P14 AI 链路统一异常 AiErrorCodeException
 * ----------------------------------------------------------------------------
 * 携带 {@link AiErrorCodeEnum} 的运行时异常：桥接层、健康探针、以及后续任何 AI 子链路
 * 需要「带 code 上抛」时统一使用本异常，避免 message 字符串里再拼零散错误文本。
 *
 * 约定：
 *   - getMessage() 面向调用方，包含 code/type 前缀便于日志检索，但不含堆栈与上游 body；
 *   - cause 保留原始异常（受 ai.bridge.exception.passthrough 控制由调用方决定是否挂）；
 *   - 序列化到返回体时使用 {@link #toView()}，字段与审计/监控完全一致。
 * ============================================================================
 */
public class AiErrorCodeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 统一异常码。 */
    private final AiErrorCodeEnum errorCode;

    /**
     * 按统一码构造异常（使用枚举默认提示）。
     *
     * @param errorCode 统一码
     */
    public AiErrorCodeException(AiErrorCodeEnum errorCode) {
        this(errorCode, errorCode.getMessage(), null);
    }

    /**
     * 按统一码 + 明细构造异常。
     *
     * @param errorCode 统一码
     * @param detail    明细（可为空）
     */
    public AiErrorCodeException(AiErrorCodeEnum errorCode, String detail) {
        this(errorCode, detail, null);
    }

    /**
     * 按统一码 + 明细 + 原始异常构造。
     *
     * @param errorCode 统一码
     * @param detail    明细（可为空）
     * @param cause     原始异常（可为空）
     */
    public AiErrorCodeException(AiErrorCodeEnum errorCode, String detail, Throwable cause) {
        super(prefix(errorCode) + (detail == null || detail.isBlank() ? errorCode.getMessage() : detail), cause);
        this.errorCode = errorCode;
    }

    /** 统一异常码。 */
    public AiErrorCodeEnum errorCode() {
        return errorCode;
    }

    /** 数值码。 */
    public int code() {
        return errorCode.getCode();
    }

    /** 机器名。 */
    public String type() {
        return errorCode.getType();
    }

    /** 大类。 */
    public String category() {
        return errorCode.getCategory();
    }

    /** 是否建议重试。 */
    public boolean retryable() {
        return errorCode.isRetryable();
    }

    /** 返回体视图（code/category/type/message/retryable/alertLevel）。 */
    public java.util.Map<String, Object> toView() {
        return errorCode.toView();
    }

    private static String prefix(AiErrorCodeEnum errorCode) {
        return "[code=" + errorCode.getCode() + " type=" + errorCode.getType()
                + " category=" + errorCode.getCategory() + "] ";
    }
}
