package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamSink;
import com.rag.bridge.langchain4j.stream.StreamRouteProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P16 流式调试记录器 StreamDebugRecorder（内存环形，仅内部只读观测）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 以装饰器方式包装 SseStreamSink，逐条记录 P15 标准报文的
 *      seq / event / 时间戳 / 与上一事件的间隔（节流间隔）/ chunk 字数 / 错误码；
 *   2. 维护单条流的摘要：事件数、chunk 数、累计字数、终态、错误码、审计状态；
 *   3. 环形淘汰：超过 ai.agent.stream.debug.max-entries 时丢弃最旧的流；
 *   4. ai.agent.stream.debug.enabled=false 时完全不记录，且接口层返回 403（门禁③）。
 *
 * 约束：只读旁路——记录异常绝不向外抛，不影响业务流；不新增线程池；
 * 生产可一键关闭（Nacos 热刷新，门禁④）。
 * ============================================================================
 */
@Component
public class StreamDebugRecorder {

    /** 单条流最多保留的事件数，防止长回答撑爆内存。 */
    private static final int MAX_EVENTS_PER_TRACE = 500;

    /** 摘要/详情中的文本预览上限。 */
    private static final int TEXT_PREVIEW_CHARS = 200;

    private final StreamRouteProperties properties;

    /** 插入序 Map，配合 synchronized 淘汰最旧条目。 */
    private final Map<String, Trace> traces = new LinkedHashMap<>();

    private long droppedEvents;

    private long droppedTraces;

    private String lastTraceId;

    public StreamDebugRecorder(StreamRouteProperties properties) {
        this.properties = properties;
    }

    /**
     * 包装输出端；调试关闭或 traceId 为空时原样返回（零开销）。
     *
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param user      用户
     * @param query     用户问题
     * @param delegate  真实输出端
     * @return 包装后的输出端
     */
    public SseStreamSink wrap(String traceId, Long sessionId, String user, String query, SseStreamSink delegate) {
        if (delegate == null) {
            return null;
        }
        if (traceId == null || !properties.debugEnabled()) {
            return delegate;
        }
        Trace trace = begin(traceId, sessionId, user, query);
        return packet -> {
            record(trace, packet);
            delegate.emit(packet);
        };
    }

    /**
     * 登记一条流（已存在则复用）。
     *
     * @return 流记录
     */
    private Trace begin(String traceId, Long sessionId, String user, String query) {
        synchronized (this) {
            Trace existing = traces.get(traceId);
            if (existing != null) {
                return existing;
            }
            Trace trace = new Trace(traceId, sessionId, user, query, System.currentTimeMillis());
            traces.put(traceId, trace);
            lastTraceId = traceId;
            int max = properties.clampedMaxEntries();
            while (traces.size() > max) {
                String eldest = traces.keySet().iterator().next();
                traces.remove(eldest);
                droppedTraces++;
            }
            return trace;
        }
    }

    /**
     * 记录单个报文（任何异常都不外抛）。
     */
    private void record(Trace trace, SseStreamPacket packet) {
        if (packet == null) {
            return;
        }
        try {
            synchronized (this) {
                if (trace.events.size() >= MAX_EVENTS_PER_TRACE) {
                    droppedEvents++;
                    return;
                }
                long now = System.currentTimeMillis();
                long delta = trace.lastEventAt == null ? 0L : Math.max(0L, now - trace.lastEventAt);
                Map<String, Object> data = packet.getData() == null ? Map.of() : packet.getData();
                Map<String, Object> event = new LinkedHashMap<>();
                event.put("seq", packet.getSeq());
                event.put("event", packet.getEvent());
                event.put("at", now);
                event.put("deltaMs", delta);
                Integer chars = charsOf(packet, data);
                if (chars != null) {
                    event.put("chars", chars);
                    trace.totalChars += chars;
                }
                if ("chunk".equals(packet.getEvent())) {
                    trace.chunkCount++;
                    Object index = data.get("index");
                    if (index != null) {
                        event.put("index", index);
                    }
                }
                if (packet.getCode() != null) {
                    event.put("code", packet.getCode());
                    trace.errorCode = packet.getCode();
                }
                if (packet.getType() != null) {
                    event.put("type", packet.getType());
                    trace.errorType = packet.getType();
                }
                if (packet.getMessage() != null) {
                    event.put("message", packet.getMessage());
                    trace.errorMessage = packet.getMessage();
                }
                Object tool = data.get("tool");
                if (tool != null) {
                    event.put("tool", tool);
                }
                Object latency = data.get("latencyMs");
                if (latency != null) {
                    event.put("latencyMs", latency);
                }
                String text = textOf(packet, data);
                if (text != null) {
                    event.put("text", preview(text));
                }
                trace.events.add(event);
                trace.lastEventAt = now;
                trace.lastEvent = packet.getEvent();
                // seq 连续性：正常应严格 +1（meta=1 起），乱序/丢片会在详情里标记
                if (trace.lastSeq != null && packet.getSeq() != trace.lastSeq + 1) {
                    trace.seqAnomalies.add(packet.getSeq());
                }
                trace.lastSeq = packet.getSeq();
                if ("completion".equals(packet.getEvent())) {
                    trace.status = "COMPLETED";
                    trace.endedAt = now;
                } else if ("error".equals(packet.getEvent())) {
                    trace.status = "FAILED";
                    trace.endedAt = now;
                }
            }
        } catch (RuntimeException ex) {
            // 观测旁路：绝不影响业务流
        }
    }

    /**
     * 记录审计终态（完成/失败/断连）。
     *
     * @param traceId 链路 ID
     * @param status  COMPLETED / FAILED / INTERRUPTED
     * @param detail  终态说明（错误类型或断连原因）
     */
    public void noteAudit(String traceId, String status, String detail) {
        if (traceId == null || !properties.debugEnabled()) {
            return;
        }
        synchronized (this) {
            Trace trace = traces.get(traceId);
            if (trace == null) {
                return;
            }
            trace.auditStatus = status;
            trace.auditDetail = detail;
            if (trace.endedAt == null) {
                trace.endedAt = System.currentTimeMillis();
                trace.status = status == null ? trace.status : status;
            }
        }
    }

    /**
     * 列表（按开始时间倒序）。
     *
     * @param sessionId 会话过滤，null=全部
     * @param limit     返回条数
     * @return 摘要列表
     */
    public List<Map<String, Object>> list(Long sessionId, int limit) {
        int effective = limit <= 0 ? properties.clampedListLimit() : Math.min(limit, properties.clampedListLimit());
        synchronized (this) {
            List<Trace> snapshot = new ArrayList<>(traces.values());
            Collections.reverse(snapshot);
            List<Map<String, Object>> result = new ArrayList<>();
            for (Trace trace : snapshot) {
                if (sessionId != null && !sessionId.equals(trace.sessionId)) {
                    continue;
                }
                if (result.size() >= effective) {
                    break;
                }
                result.add(summary(trace));
            }
            return result;
        }
    }

    /**
     * 详情（含完整事件序列）。
     *
     * @param traceId 链路 ID
     * @return 详情，缺失返回 null
     */
    public Map<String, Object> detail(String traceId) {
        synchronized (this) {
            Trace trace = traceId == null ? null : traces.get(traceId);
            if (trace == null) {
                return null;
            }
            Map<String, Object> detail = summary(trace);
            detail.put("events", new ArrayList<>(trace.events));
            detail.put("seqAnomalies", new ArrayList<>(trace.seqAnomalies));
            detail.put("seqMonotonic", trace.seqAnomalies.isEmpty());
            detail.put("auditStatus", trace.auditStatus);
            detail.put("auditDetail", trace.auditDetail);
            detail.put("errorCode", trace.errorCode);
            detail.put("errorType", trace.errorType);
            detail.put("errorMessage", trace.errorMessage);
            return detail;
        }
    }

    /**
     * 记录器状态。
     *
     * @return Map
     */
    public Map<String, Object> status() {
        synchronized (this) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("enabled", properties.debugEnabled());
            map.put("traces", traces.size());
            map.put("maxEntries", properties.clampedMaxEntries());
            map.put("listLimit", properties.clampedListLimit());
            map.put("droppedTraces", droppedTraces);
            map.put("droppedEvents", droppedEvents);
            map.put("maxEventsPerTrace", MAX_EVENTS_PER_TRACE);
            map.put("lastTraceId", lastTraceId);
            map.put("legacyRouteEnabled", properties.legacyRouteEnabled());
            map.put("stressMaxConcurrency", properties.clampedStressConcurrency());
            return map;
        }
    }

    /**
     * 清空内存记录。
     *
     * @return 清理条数
     */
    public int clear() {
        synchronized (this) {
            int size = traces.size();
            traces.clear();
            lastTraceId = null;
            return size;
        }
    }

    private Map<String, Object> summary(Trace trace) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("traceId", trace.traceId);
        map.put("sessionId", trace.sessionId);
        map.put("user", trace.user);
        map.put("query", trace.query);
        map.put("status", trace.status);
        map.put("auditStatus", trace.auditStatus);
        map.put("startedAt", trace.startedAt);
        map.put("endedAt", trace.endedAt);
        map.put("durationMs", trace.endedAt == null ? 0L : Math.max(0L, trace.endedAt - trace.startedAt));
        map.put("eventCount", trace.events.size());
        map.put("chunkCount", trace.chunkCount);
        map.put("totalChars", trace.totalChars);
        map.put("lastEvent", trace.lastEvent);
        map.put("errorCode", trace.errorCode);
        map.put("seqMonotonic", trace.seqAnomalies.isEmpty());
        return map;
    }

    private static Integer charsOf(SseStreamPacket packet, Map<String, Object> data) {
        if ("chunk".equals(packet.getEvent())) {
            Object text = data.get("text");
            return text == null ? 0 : text.toString().length();
        }
        if ("completion".equals(packet.getEvent())) {
            Object chars = data.get("chars");
            if (chars instanceof Number number) {
                return number.intValue();
            }
        }
        return null;
    }

    private static String textOf(SseStreamPacket packet, Map<String, Object> data) {
        if ("chunk".equals(packet.getEvent())) {
            Object text = data.get("text");
            return text == null ? null : text.toString();
        }
        if ("completion".equals(packet.getEvent())) {
            Object reply = data.get("reply");
            return reply == null ? null : reply.toString();
        }
        return null;
    }

    private static String preview(String text) {
        return text.length() <= TEXT_PREVIEW_CHARS ? text : text.substring(0, TEXT_PREVIEW_CHARS) + "…";
    }

    /**
     * 单条流的可变记录。
     */
    private static final class Trace {

        private final String traceId;

        private final Long sessionId;

        private final String user;

        private final String query;

        private final long startedAt;

        private final List<Map<String, Object>> events = new ArrayList<>();

        private final List<Long> seqAnomalies = new ArrayList<>();

        private Long lastSeq;

        private Long lastEventAt;

        private Long endedAt;

        private String status = "RUNNING";

        private String lastEvent;

        private String auditStatus;

        private String auditDetail;

        private Integer errorCode;

        private String errorType;

        private String errorMessage;

        private int chunkCount;

        private long totalChars;

        private Trace(String traceId, Long sessionId, String user, String query, long startedAt) {
            this.traceId = traceId;
            this.sessionId = sessionId;
            this.user = user;
            this.query = query;
            this.startedAt = startedAt;
        }
    }
}
