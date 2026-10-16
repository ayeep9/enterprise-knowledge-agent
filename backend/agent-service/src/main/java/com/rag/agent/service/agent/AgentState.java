package com.rag.agent.service.agent;

/**
 * ============================================================================
 * Agent 状态枚举（契约 §5.6：状态机驱动 ReAct 循环）
 * ----------------------------------------------------------------------------
 * 状态迁移：
 *   IDLE → RUNNING → TOOL_WAIT → RUNNING → ... → COMPLETED / FAILED
 *   （P3 扩展：TOOL_WAIT → WAITING_APPROVAL → RUNNING，人工审批高风险工具）
 */
public enum AgentState {
    /** 空闲（刚创建，尚未开始） */
    IDLE,
    /** 运行中（正在调用 LLM 推理/决策） */
    RUNNING,
    /** 等待工具执行结果（工具调用已发出） */
    TOOL_WAIT,
    /** 等待人工审批（P3 HITL 接入高风险工具后启用） */
    WAITING_APPROVAL,
    /** 完成（已产出最终答案） */
    COMPLETED,
    /** 失败（不可恢复错误） */
    FAILED
}
