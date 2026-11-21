package com.rag.agent.toolkit.audit;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 审计业务对象 ToolAuditBO（P12）
 * ----------------------------------------------------------------------------
 * 业务层 → 接口层的中间对象：与数据库实体解耦，
 * 禁止 Controller 直接透传 {@link ToolAuditEntity}（表结构变化不泄漏到 API）。
 * VO 由 BO 脱敏转换而来。
 * ============================================================================
 *
 * @param id            主键
 * @param traceId       链路 ID
 * @param sessionId     会话 ID
 * @param toolName      工具标识
 * @param userId        调用人
 * @param success       是否成功
 * @param errorType     异常类型
 * @param errorMessage  异常信息（已脱敏）
 * @param inputSummary  入参摘要（已脱敏）
 * @param outputSummary 出参摘要（已脱敏）
 * @param latencyMs     耗时
 * @param createTime    发生时间
 */
public record ToolAuditBO(Long id, String traceId, Long sessionId, String toolName, String userId,
                          boolean success, String errorType, String errorMessage, String inputSummary,
                          String outputSummary, Integer latencyMs, LocalDateTime createTime) {

    /**
     * 实体 → BO。
     *
     * @param e 实体
     * @return BO
     */
    public static ToolAuditBO from(ToolAuditEntity e) {
        return new ToolAuditBO(e.getId(), e.getTraceId(), e.getSessionId(), e.getToolName(),
                e.getUserId(), Boolean.TRUE.equals(e.getSuccess()), e.getErrorType(), e.getErrorMessage(),
                e.getInputSummary(), e.getOutputSummary(), e.getLatencyMs(), e.getCreateTime());
    }
}
