package com.rag.agent.toolkit.error;

/**
 * ============================================================================
 * 工具异常分类 ToolErrorType（P11）
 * ----------------------------------------------------------------------------
 * 模型可据此自主决策：参数非法/无权限/限流属于「不可重试」，应改写入参或回复用户；
 * 下游超时属于「可重试」；业务异常由工具自身语义决定（默认不可重试）。
 * ============================================================================
 */
public enum ToolErrorType {

    /** 入参缺失、类型不符、为空、正则/范围校验失败。 */
    INVALID_ARGUMENT("INVALID_ARGUMENT", false),

    /** 当前登录用户无工具权限（白名单或 doc:read 等业务权限不通过）。 */
    FORBIDDEN("FORBIDDEN", false),

    /** 触发单用户每分钟限流。 */
    RATE_LIMITED("RATE_LIMITED", true),

    /** 工具被注解或 Nacos 配置关停（正常链路不会走到，防御性拦截）。 */
    TOOL_DISABLED("TOOL_DISABLED", false),

    /** 工具业务代码抛出的异常。 */
    BUSINESS_ERROR("BUSINESS_ERROR", false),

    /** 下游依赖超时（HTTP/Socket/异步等待）。 */
    DOWNSTREAM_TIMEOUT("DOWNSTREAM_TIMEOUT", true);

    private final String code;

    private final boolean retryable;

    ToolErrorType(String code, boolean retryable) {
        this.code = code;
        this.retryable = retryable;
    }

    /** 对外错误码（写入异常 JSON，供模型/调用方判读）。 */
    public String code() {
        return code;
    }

    /** 是否建议重试（仅作为模型提示，不自动重试）。 */
    public boolean retryable() {
        return retryable;
    }
}
