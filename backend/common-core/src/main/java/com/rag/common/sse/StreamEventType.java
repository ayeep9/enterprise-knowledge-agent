package com.rag.common.sse;

/**
 * ============================================================================
 * P5-A 流式事件类型枚举（gateway 与 agent 共用，跨进程 SSE 事件契约）
 * ----------------------------------------------------------------------------
 * 事件序列（与单体本地 SSE 完全一致）：
 *   step(QUERY_REWRITE/DECISION/TOOL_CALL/TOOL_RESULT)* → step(ANSWER)
 *   → delta* → done → [DONE]
 *
 * Demo：内部事件通道带 X-Internal-Token；Prod：mTLS + 事件签名 + 断线续传游标。
 */
public enum StreamEventType {

    /** Agent 轨迹事件（type=QUERY_REWRITE/DECISION/...，含 detail） */
    STEP("step"),

    /** LLM 回复增量（data.text=一段文本） */
    DELTA("delta"),

    /** 结束事件（data.reply/tokens/latencyMs/traceId/sessionId，异常时含 error） */
    DONE("done"),

    /** OpenAI 结束标记 data 载荷 */
    DONE_MARKER("[DONE]");

    /** SSE event 名（写入 text/event-stream 的 event: 字段） */
    private final String eventName;

    StreamEventType(String eventName) {
        this.eventName = eventName;
    }

    public String eventName() {
        return eventName;
    }
}
