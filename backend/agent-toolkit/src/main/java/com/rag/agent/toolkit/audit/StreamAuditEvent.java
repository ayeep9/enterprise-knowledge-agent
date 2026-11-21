package com.rag.agent.toolkit.audit;

/**
 * ============================================================================
 * P15 流式审计事件 StreamAuditEvent
 * ----------------------------------------------------------------------------
 * 一次流式会话在开始/完成/中断/失败时各产生一条事件，由 ToolAuditService.publishStream
 * 转成 tool=agent-stream 的审计记录异步落库（复用 P12 的 agent_tool_audit 表与脱敏）。
 *
 * @param traceId       链路 ID
 * @param sessionId     会话 ID（复用 agent_tool_audit.session_id）
 * @param user          用户
 * @param status        流式状态
 * @param code          P14 统一错误码（正常为 0/null）
 * @param message       说明/异常摘要
 * @param inputSummary  脱敏后的输入摘要（通常是用户问题）
 * @param outputSummary 脱敏后的输出摘要（累计回复前缀，中断时即已推送部分）
 * @param latencyMs     耗时（毫秒）
 * @param timestamp     发生时间戳
 * ============================================================================
 */
public record StreamAuditEvent(String traceId, Long sessionId, String user, StreamAuditStatus status,
                               Integer code, String message, String inputSummary, String outputSummary,
                               long latencyMs, long timestamp) {

    /**
     * 流开始事件。
     *
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param user      用户
     * @param query     用户问题
     * @return 事件
     */
    public static StreamAuditEvent started(String traceId, Long sessionId, String user, String query) {
        return new StreamAuditEvent(traceId, sessionId, user, StreamAuditStatus.STREAM_STARTED, null, "流式会话开始",
                query, null, 0L, System.currentTimeMillis());
    }

    /**
     * 流完成事件。
     *
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param user      用户
     * @param query     用户问题
     * @param reply     完整回复
     * @param latencyMs 耗时
     * @return 事件
     */
    public static StreamAuditEvent completed(String traceId, Long sessionId, String user, String query,
                                             String reply, long latencyMs) {
        return new StreamAuditEvent(traceId, sessionId, user, StreamAuditStatus.STREAM_COMPLETED, 0, "流式会话完成",
                query, reply, latencyMs, System.currentTimeMillis());
    }

    /**
     * 流中断事件（断连/超时）。
     *
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param user      用户
     * @param query     用户问题
     * @param partial   已推送的部分回复
     * @param reason    原因
     * @param latencyMs 耗时
     * @return 事件
     */
    public static StreamAuditEvent interrupted(String traceId, Long sessionId, String user, String query,
                                               String partial, String reason, long latencyMs) {
        return new StreamAuditEvent(traceId, sessionId, user, StreamAuditStatus.STREAM_INTERRUPTED, null,
                reason, query, partial, latencyMs, System.currentTimeMillis());
    }

    /**
     * 流失败事件。
     *
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param user      用户
     * @param query     用户问题
     * @param partial   已推送的部分回复
     * @param code      P14 错误码
     * @param message   异常摘要
     * @param latencyMs 耗时
     * @return 事件
     */
    public static StreamAuditEvent failed(String traceId, Long sessionId, String user, String query,
                                          String partial, Integer code, String message, long latencyMs) {
        return new StreamAuditEvent(traceId, sessionId, user, StreamAuditStatus.STREAM_FAILED, code, message,
                query, partial, latencyMs, System.currentTimeMillis());
    }
}
