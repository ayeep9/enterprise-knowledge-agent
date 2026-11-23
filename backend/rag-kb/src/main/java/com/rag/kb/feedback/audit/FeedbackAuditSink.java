package com.rag.kb.feedback.audit;

/**
 * ============================================================================
 * 反馈审计接口 FeedbackAuditSink（P24，交付物 7）
 * ----------------------------------------------------------------------------
 * 事件：FEEDBACK_SUBMITTED / FEEDBACK_REFLOED / FEEDBACK_RETRY_FAILED。
 * 实现复用 P12 审计表（tool_name=kb-feedback），携带 traceId、operator、
 * sessionId、messageId，便于从反馈追溯到具体问答轮次。
 * ============================================================================
 */
public interface FeedbackAuditSink {

    /**
     * 记录一条反馈事件。
     *
     * @param event     事件名
     * @param operator  操作人
     * @param kbId      空间
     * @param sessionId 会话
     * @param messageId 消息
     * @param traceId   链路 ID
     * @param detail    详情
     */
    void onEvent(String event, String operator, String kbId, Long sessionId, String messageId,
                 String traceId, String detail);
}
