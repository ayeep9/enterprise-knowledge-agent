package com.rag.bridge.langchain4j.stream;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * ============================================================================
 * P15 标准 SSE 报文 SseStreamPacket
 * ----------------------------------------------------------------------------
 * 统一 data 结构：event / traceId / sessionId / seq / code / type / message /
 * data / timestamp。前端只需按 event 分支：
 *   meta        → data{model,temperature,topP,maxTokens,throttle}
 *   chunk       → data{text,index}
 *   tool_call   → data{tool,arguments,callId}
 *   tool_result → data{tool,result,latencyMs,callId}
 *   completion  → data{reply,chars,durationMs,tokens}
 *   error       → code/type/message + data{category,retryable,alertLevel}
 *
 * 约束：code/type 只对 error 事件填充；其余事件留空，避免前端误判。
 * ============================================================================
 */
public final class SseStreamPacket {

    /** 事件名（meta/chunk/tool_call/tool_result/completion/error）。 */
    private final String event;

    /** 链路 ID。 */
    private final String traceId;

    /** 会话 ID。 */
    private final Long sessionId;

    /** 事件序号，从 1 开始单调递增，用于前端断点/乱序检测。 */
    private final long seq;

    /** P14 统一异常码（仅 error）。 */
    private final Integer code;

    /** 异常稳定机器名（仅 error）。 */
    private final String type;

    /** 异常提示（仅 error）。 */
    private final String message;

    /** 事件负载。 */
    private final Map<String, Object> data;

    /** 服务器时间戳（毫秒）。 */
    private final long timestamp;

    private SseStreamPacket(SseStreamEvent event, String traceId, Long sessionId, long seq, Integer code,
                            String type, String message, Map<String, Object> data, long timestamp) {
        this.event = event.eventName();
        this.traceId = traceId;
        this.sessionId = sessionId;
        this.seq = seq;
        this.code = code;
        this.type = type;
        this.message = message;
        this.data = data == null ? Map.of() : data;
        this.timestamp = timestamp;
    }

    /**
     * 构造普通事件。
     *
     * @param event     事件类型
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param seq       序号
     * @param data      负载
     * @return 报文
     */
    public static SseStreamPacket of(SseStreamEvent event, String traceId, Long sessionId, long seq,
                                     Map<String, Object> data) {
        return new SseStreamPacket(event, traceId, sessionId, seq, null, null, null, data,
                System.currentTimeMillis());
    }

    /**
     * 构造 error 事件。
     *
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param seq       序号
     * @param code      P14 统一码
     * @param type      稳定机器名
     * @param message   提示
     * @param data      附加负载（category/retryable/alertLevel）
     * @return 报文
     */
    public static SseStreamPacket error(String traceId, Long sessionId, long seq, int code, String type,
                                        String message, Map<String, Object> data) {
        return new SseStreamPacket(SseStreamEvent.ERROR, traceId, sessionId, seq, code, type, message, data,
                System.currentTimeMillis());
    }

    public String getEvent() {
        return event;
    }

    public String getTraceId() {
        return traceId;
    }

    public Long getSessionId() {
        return sessionId;
    }

    public long getSeq() {
        return seq;
    }

    public Integer getCode() {
        return code;
    }

    public String getType() {
        return type;
    }

    public String getMessage() {
        return message;
    }

    public Map<String, Object> getData() {
        return data;
    }

    public long getTimestamp() {
        return timestamp;
    }

    /**
     * 复制报文并对 message / data 中所有字符串做变换（P30 脱敏用）。
     *
     * @param mapper 字符串变换（如掩码）
     * @return 新报文，原报文不变
     */
    public SseStreamPacket mapTexts(UnaryOperator<String> mapper) {
        Map<String, Object> copy = new LinkedHashMap<>();
        data.forEach((k, v) -> copy.put(k, mapValue(v, mapper)));
        return new SseStreamPacket(SseStreamEvent.of(event), traceId, sessionId, seq, code, type,
                message == null ? null : mapper.apply(message), copy, timestamp);
    }

    private static Object mapValue(Object value, UnaryOperator<String> mapper) {
        if (value instanceof String s) {
            return mapper.apply(s);
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(k, mapValue(v, mapper)));
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(mapValue(item, mapper));
            }
            return out;
        }
        return value;
    }

    /**
     * SSE data 负载（Map 形式，交由 Spring 的 Jackson 转换器序列化，避免手工拼 JSON）。
     *
     * @return 有序 Map（省略 null 字段）
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("event", event);
        map.put("traceId", traceId);
        if (sessionId != null) {
            map.put("sessionId", sessionId);
        }
        map.put("seq", seq);
        if (code != null) {
            map.put("code", code);
        }
        if (type != null) {
            map.put("type", type);
        }
        if (message != null) {
            map.put("message", message);
        }
        map.put("data", data);
        map.put("timestamp", timestamp);
        return map;
    }
}
