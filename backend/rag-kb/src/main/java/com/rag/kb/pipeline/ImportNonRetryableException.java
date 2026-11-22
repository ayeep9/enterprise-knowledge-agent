package com.rag.kb.pipeline;

/**
 * ============================================================================
 * 不可重试导入异常 ImportNonRetryableException（P17）
 * ----------------------------------------------------------------------------
 * 文件损坏、格式非法、解析为空等场景抛本异常 → 任务直接 FAILED，不进重试队列
 * （门禁②）；可重试异常（模型超时/Milvus 临时不可用）保持原始异常类型。
 * ============================================================================
 */
public class ImportNonRetryableException extends RuntimeException {

    private final String errorType;

    /**
     * 构造。
     *
     * @param errorType 异常分类（写入任务表 error_type）
     * @param message   原因
     */
    public ImportNonRetryableException(String errorType, String message) {
        super(message);
        this.errorType = errorType;
    }

    /**
     * 构造（带 cause）。
     *
     * @param errorType 异常分类
     * @param message   原因
     * @param cause     原始异常
     */
    public ImportNonRetryableException(String errorType, String message, Throwable cause) {
        super(message, cause);
        this.errorType = errorType;
    }

    /** 异常分类。 */
    public String getErrorType() {
        return errorType;
    }
}
