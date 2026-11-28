package com.rag.bridge.langchain4j.stream;

/**
 * ============================================================================
 * P15 标准 SSE 事件枚举 SseStreamEvent
 * ----------------------------------------------------------------------------
 * 固定七类事件，前端按 event 字段统一解析，禁止自由文本/裸 JSON 混用：
 *   meta        ：流开始，携带模型参数与节流配置（不含正文）
 *   chunk       ：增量正文分片（已按 chunk-size / min-interval-ms 节流合并）
 *   tool_call   ：工具调用开始（工具名 + 入参结构）
 *   tool_result ：工具调用结束（工具名 + 结果摘要 + 耗时）
 *   tool_detail ：工具调用明细（P30，工具名 + 入参摘要 + 出参摘要 + 耗时，开关控制）
 *   completion  ：正常结束（累计全文 + token 用量 + 总耗时）
 *   error       ：异常结束（P14 统一 AiErrorCode 的 code/type/message）
 *
 * 约束：新增事件必须同时在前端解析器登记；事件名保持小写下划线。
 * ============================================================================
 */
public enum SseStreamEvent {

    /** 流开始元信息。 */
    META("meta"),
    /** 增量正文分片。 */
    CHUNK("chunk"),
    /** 工具调用开始。 */
    TOOL_CALL("tool_call"),
    /** 工具调用结束。 */
    TOOL_RESULT("tool_result"),
    /** 工具调用明细（P30，默认关闭）。 */
    TOOL_DETAIL("tool_detail"),
    /** 正常结束。 */
    COMPLETION("completion"),
    /** 异常结束。 */
    ERROR("error");

    private final String eventName;

    SseStreamEvent(String eventName) {
        this.eventName = eventName;
    }

    /**
     * SSE event 字段值。
     *
     * @return 小写事件名
     */
    public String eventName() {
        return eventName;
    }

    /**
     * 按事件名反查（大小写不敏感）。
     *
     * @param name 事件名
     * @return 枚举；未命中返回 null
     */
    public static SseStreamEvent of(String name) {
        if (name == null) {
            return null;
        }
        for (SseStreamEvent e : values()) {
            if (e.eventName.equalsIgnoreCase(name.trim())) {
                return e;
            }
        }
        return null;
    }
}
