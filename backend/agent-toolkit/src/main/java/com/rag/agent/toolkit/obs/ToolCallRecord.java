package com.rag.agent.toolkit.obs;

/**
 * ============================================================================
 * 工具调用埋点记录 ToolCallRecord（P11）
 * ----------------------------------------------------------------------------
 * 一次工具调用的结构化埋点：链路 ID、会话、工具、用户、成功与否、异常分类、
 * 脱敏后的入参/出参摘要、耗时。内存环形缓冲保留最近 200 条供 /status 观察，
 * 同时通过 {@link ToolCallRecorder} 落 tool_records 表（复用 P10 留痕链路）。
 * ============================================================================
 *
 * @param traceId       链路 ID（MDC）
 * @param sessionId     会话 ID（可空）
 * @param tool          工具名
 * @param user          调用者
 * @param ok            是否成功
 * @param errorType     异常分类（成功为 null）
 * @param errorMessage  异常信息（成功为 null）
 * @param inputSummary  脱敏入参摘要
 * @param outputSummary 脱敏出参摘要
 * @param latencyMs     耗时（毫秒）
 * @param timestamp     发生时间戳
 */
public record ToolCallRecord(String traceId, Long sessionId, String tool, String user, boolean ok,
                             String errorType, String errorMessage, String inputSummary,
                             String outputSummary, long latencyMs, long timestamp) {
}
