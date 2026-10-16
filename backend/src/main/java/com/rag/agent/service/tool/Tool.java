package com.rag.agent.service.tool;

import java.util.Map;

/**
 * ============================================================================
 * Agent 工具统一接口 Tool（契约 §5.7：插件式注册）
 * ----------------------------------------------------------------------------
 * 插件机制：实现本接口 + 标注 @Component，即被 {@link ToolRegistry} 自动收集；
 * ReAct 循环通过 ToolRegistry 按名查找并执行。
 *
 * 演示代码（Demo）：execute 同步阻塞、无超时控制；
 * 生产推荐写法（Prod）：
 *   - execute 加超时与熔断（Resilience4j）、结果落 tool_records 表审计、
 *   - 高风险工具必须走 HumanApprovalService（P3 HITL）二次确认。
 */
public interface Tool {

    /**
     * 工具名（OpenAI function calling 的 function.name，全局唯一）。
     *
     * @return 工具名（小写下划线风格，如 knowledge_retrieval）
     */
    String name();

    /**
     * 工具描述（塞进 LLM system prompt，决定模型是否选用本工具）。
     *
     * @return 描述文本
     */
    String description();

    /**
     * 参数 JSON Schema（properties 部分），由 ToolRegistry 包装为 OpenAI tools 定义。
     *
     * @return 参数 schema（key=参数名，value=schema 片段）
     */
    Map<String, Object> parameters();

    /**
     * 执行工具。
     *
     * @param args 模型产出的参数（含 ReActLoop 注入的隐藏上下文键 __ 前缀）
     * @return 工具执行结果文本（会回灌给 LLM；超长由 MessageTruncator 截断）
     * @throws Exception 执行异常（由 ReActLoop 捕获为错误文本，Agent 可自解释）
     */
    String execute(Map<String, Object> args) throws Exception;

    /**
     * 是否高风险工具（P3 HITL：需人工审批后才允许执行）。
     *
     * @return 默认 false（P2 两个工具均为只读，无高风险）
     */
    default boolean isHighRisk() {
        return false;
    }

    /**
     * 高风险审批原因（isHighRisk=true 时填充）。
     *
     * @return 审批说明
     */
    default String approvalReason() {
        return "";
    }
}
