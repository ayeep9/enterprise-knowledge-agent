package com.rag.common.obs;

/**
 * ============================================================================
 * P30 工具调用指标出口（跨模块回调）
 * ----------------------------------------------------------------------------
 * toolkit 模块不直接依赖 micrometer（避免把监控实现绑进工具运行时），
 * 由业务模块实现该接口并注册为 Bean，工具切面通过 ObjectProvider 可选注入。
 * 实现方负责打点维度：工具名 / 引擎 / 租户 / 空间 / 成功状态 / 错误类型 / 耗时。
 * ============================================================================
 */
public interface ToolMetricsSink {

    /**
     * 一次工具调用结束（成功或失败）时回调。
     *
     * @param toolName  工具名
     * @param tenantId  租户
     * @param spaceId   知识空间（缺失为 unknown）
     * @param success   是否成功
     * @param errorType 错误类型（成功时为空）
     * @param latencyMs 耗时
     */
    void onToolCall(String toolName, String tenantId, String spaceId,
                    boolean success, String errorType, long latencyMs);
}
