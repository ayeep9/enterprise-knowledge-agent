package com.rag.agent.metrics;

import com.rag.common.obs.ToolMetricsSink;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 工具指标出口适配 AgentToolMetricsSink（P30）
 * ----------------------------------------------------------------------------
 * 把 toolkit 的工具调用回调接到 {@link AgentMetricsService}：
 *   - 成功/失败都记 rag_agent_tool_calls_total 与耗时直方图（带 space 标签）；
 *   - 失败额外记 rag_agent_tool_error_total（按错误类型分桶）。
 * 开关沿用 rag.agent.metrics.enabled，关闭时服务内部短路。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class AgentToolMetricsSink implements ToolMetricsSink {

    private final AgentMetricsService metrics;

    @Override
    public void onToolCall(String toolName, String tenantId, String spaceId,
                           boolean success, String errorType, long latencyMs) {
        metrics.recordTool(toolName, engine(), spaceId, success, latencyMs);
        if (!success) {
            metrics.recordToolError(toolName, engine(), spaceId, errorType);
        }
    }

    /** 当前引擎（工具调用线程内读 MDC，缺失按配置模式回退）。 */
    private String engine() {
        String engine = org.slf4j.MDC.get(AgentTraceTags.KEY_ENGINE_MODE);
        return engine == null || engine.isBlank() ? "unknown" : engine;
    }
}
