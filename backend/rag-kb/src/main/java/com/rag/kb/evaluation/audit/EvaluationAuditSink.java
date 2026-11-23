package com.rag.kb.evaluation.audit;

/**
 * ============================================================================
 * 评估审计出口 EvaluationAuditSink（P23 交付物 9）
 * ----------------------------------------------------------------------------
 * 事件：TASK_CREATED / TASK_STOPPED / SAMPLE_VIEWED(可选) / TICKET_ASSIGNED /
 *       SCORE_SUBMITTED / EXPORTED / TICKET_REJECTED(权限拒绝)。
 * 落库实现见 EvaluationAuditPublisher（复用 agent_tool_audit，tool_name=kb-evaluation）。
 * ============================================================================
 */
public interface EvaluationAuditSink {

    /**
     * 记录一次评估操作。
     *
     * @param event    事件名
     * @param taskId   任务 ID（可空）
     * @param sampleId 样本 ID（可空）
     * @param operator 操作人
     * @param detail   细节（自动截断）
     */
    void onEvent(String event, Long taskId, Long sampleId, String operator, String detail);
}
