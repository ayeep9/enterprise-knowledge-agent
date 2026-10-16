package com.rag.agent.service.agent;

/**
 * RabbitMQ 审批执行消息体（P4c）。
 * 执行时以 approvalId 为幂等键从 DB/Redis 重载全部上下文；其余字段仅作可观测留痕。
 *
 * @param approvalId 审批单 ID（幂等键）
 * @param docId       高危目标文档 ID（留痕，可选）
 * @param taskId      任务/上下文 ID（= Redis ctx key 后缀）
 * @param userId      申请人（留痕）
 * @param ctxId       上下文 ID（与 taskId 一致，便于日志关联）
 */
public record ApprovalTaskMessage(Long approvalId, Long docId, String taskId,
                                  String userId, String ctxId) {
}
