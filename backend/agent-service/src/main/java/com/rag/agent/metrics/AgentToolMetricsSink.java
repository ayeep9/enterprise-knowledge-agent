package com.rag.agent.metrics;

import com.rag.common.obs.ToolMetricsSink;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * ============================================================================
 * 工具指标出口 AgentToolMetricsSink（P30 引入，P31 修 space 维度）
 * ----------------------------------------------------------------------------
 * 把 toolkit 的工具调用回调接到 {@link AgentMetricsService}：
 *   - 成功/失败都记 rag_agent_tool_calls_total 与耗时直方图（带 space 标签）；
 *   - 失败额外记 rag_agent_tool_error_total（按错误类型分桶）。
 *
 * space 不再由 toolkit 猜测：这里交给 {@link ToolSpaceResolver}，
 * 支持入参显式空间、请求头 X-Kb-Id（MDC）、docId 反查 kb_id 与可见文档集合兜底。
 * 开关沿用 rag.agent.metrics.enabled，关闭时服务内部短路。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class AgentToolMetricsSink implements ToolMetricsSink {

    private final AgentMetricsService metrics;
    private final ToolSpaceResolver spaceResolver;

    @Override
    public void onToolCall(String toolName, String tenantId, Map<String, Object> args,
                           boolean success, String errorType, long latencyMs) {
        String space = spaceResolver.resolve(args);
        metrics.recordTool(toolName, engine(), space, success, latencyMs);
        if (!success) {
            metrics.recordToolError(toolName, engine(), space, errorType);
        }
    }

    /** 当前引擎（工具调用线程内读 MDC，缺失按配置模式回退）。 */
    private String engine() {
        String engine = org.slf4j.MDC.get(AgentTraceTags.KEY_ENGINE_MODE);
        return engine == null || engine.isBlank() ? "unknown" : engine;
    }
}
