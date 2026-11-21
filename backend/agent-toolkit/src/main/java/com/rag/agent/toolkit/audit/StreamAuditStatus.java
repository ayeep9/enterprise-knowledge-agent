package com.rag.agent.toolkit.audit;

/**
 * ============================================================================
 * P15 流式审计状态 StreamAuditStatus
 * ----------------------------------------------------------------------------
 * 流式会话的四个生命周期状态，直接写入 agent_tool_audit.error_type（不新增列）：
 *   - STREAM_STARTED     ：meta 已下发、模型请求已发起；
 *   - STREAM_COMPLETED   ：收到 completion，全文已推送并写入会话；
 *   - STREAM_INTERRUPTED ：客户端断连/超时，底层推理已取消，本轮 AI 回复不写会话；
 *   - STREAM_FAILED      ：模型/工具异常，error 事件已下发（携带 P14 统一错误码）。
 *
 * 成功判定：仅 STREAM_COMPLETED 记 success=true；其余 success=false。
 * ============================================================================
 */
public enum StreamAuditStatus {

    /** 流已开始。 */
    STREAM_STARTED,

    /** 流正常完成。 */
    STREAM_COMPLETED,

    /** 客户端断连/超时中断。 */
    STREAM_INTERRUPTED,

    /** 流异常失败。 */
    STREAM_FAILED;

    /**
     * 是否成功终态。
     *
     * @return true=正常完成
     */
    public boolean success() {
        return this == STREAM_COMPLETED;
    }

    /**
     * 是否终态。
     *
     * @return true=完成/中断/失败
     */
    public boolean terminal() {
        return this != STREAM_STARTED;
    }
}
