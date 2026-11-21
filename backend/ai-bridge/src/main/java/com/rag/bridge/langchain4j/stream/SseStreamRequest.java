package com.rag.bridge.langchain4j.stream;

import dev.langchain4j.data.message.ChatMessage;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P15 流式请求 SseStreamRequest
 * ----------------------------------------------------------------------------
 * @param traceId   链路 ID
 * @param sessionId 会话 ID（可空：无会话的调试流）
 * @param messages  已组装好的上下文（系统提示 + 历史 + 本轮问题）
 * @param meta      模型参数（model/temperature/topP/maxTokens），随 meta 事件下发
 * ============================================================================
 */
public record SseStreamRequest(String traceId, Long sessionId, List<ChatMessage> messages,
                               Map<String, Object> meta) {
}
