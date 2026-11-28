package com.rag.bridge.langchain4j.stream;

import com.rag.common.error.AiErrorCodeEnum;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * P15 单条流句柄 SseStreamHandle
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 生成单调递增 seq，组装 meta/chunk/tool_call/tool_result/tool_detail/completion/error 报文；
 *   2. 维护终态（completed/failed/cancelled）CAS，保证监听器只收到一次终态；
 *   3. 持有底层 StreamCancellation：断连时先取消订阅，再回调 onCancelled；
 *   4. 绑定取消早于模型返回句柄的竞态：bind 时若已取消，立即取消底层订阅。
 *
 * 线程安全：模型回调线程与容器断连线程可能并发，所有终态/seq 均为原子操作。
 * ============================================================================
 */
public final class SseStreamHandle {

    private static final Logger log = LoggerFactory.getLogger(SseStreamHandle.class);

    private final String streamId;

    private final String traceId;

    private final Long sessionId;

    private final SseStreamSink sink;

    private final SseStreamListener listener;

    private final boolean toolEventsEnabled;

    /** P30：工具明细帧开关（独立于 tool_call/tool_result）。 */
    private final boolean toolDetailEnabled;

    private final long startedAt;

    private final AtomicLong seq = new AtomicLong();

    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private final AtomicBoolean finished = new AtomicBoolean(false);

    private final AtomicLong toolCallSeq = new AtomicLong();

    private volatile StreamCancellation cancellation;

    /**
     * 构造流句柄。
     *
     * @param streamId         流 ID
     * @param traceId          链路 ID
     * @param sessionId        会话 ID
     * @param sink             输出端
     * @param listener         生命周期监听
     * @param toolEventsEnabled 是否推送工具事件
     * @param startedAt        开始时间戳
     */
    public SseStreamHandle(String streamId, String traceId, Long sessionId, SseStreamSink sink,
                           SseStreamListener listener, boolean toolEventsEnabled, long startedAt) {
        this(streamId, traceId, sessionId, sink, listener, toolEventsEnabled, false, startedAt);
    }

    /**
     * 构造流句柄（P30 增加工具明细帧开关）。
     *
     * @param streamId          流 ID
     * @param traceId           链路 ID
     * @param sessionId         会话 ID
     * @param sink              输出端
     * @param listener          生命周期监听
     * @param toolEventsEnabled 是否推送 tool_call/tool_result
     * @param toolDetailEnabled 是否推送 tool_detail 明细帧
     * @param startedAt         开始时间戳
     */
    public SseStreamHandle(String streamId, String traceId, Long sessionId, SseStreamSink sink,
                           SseStreamListener listener, boolean toolEventsEnabled, boolean toolDetailEnabled,
                           long startedAt) {
        this.streamId = streamId;
        this.traceId = traceId;
        this.sessionId = sessionId;
        this.sink = sink;
        this.listener = listener == null ? new SseStreamListener() { } : listener;
        this.toolEventsEnabled = toolEventsEnabled;
        this.toolDetailEnabled = toolDetailEnabled;
        this.startedAt = startedAt;
    }

    /**
     * 下发 meta 事件。
     *
     * @param meta 模型参数/节流配置
     */
    public void emitMeta(Map<String, Object> meta) {
        emit(SseStreamEvent.META, meta == null ? Map.of() : new LinkedHashMap<>(meta));
        listener.onStarted(this);
    }

    /**
     * 下发一个正文分片。
     *
     * @param text 文本
     */
    public void chunk(String text) {
        if (text == null || text.isEmpty() || finished.get() || cancelled.get()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("text", text);
        data.put("index", seq.get() + 1);
        emit(SseStreamEvent.CHUNK, data);
    }

    /**
     * 下发工具调用开始事件。
     *
     * @param tool      工具名
     * @param arguments 入参
     * @return callId（未启用工具事件时返回 null）
     */
    public String toolCall(String tool, Map<String, Object> arguments) {
        if (!toolEventsEnabled || finished.get() || cancelled.get()) {
            return null;
        }
        String callId = "call-" + toolCallSeq.incrementAndGet();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", tool);
        data.put("arguments", arguments == null ? Map.of() : arguments);
        data.put("callId", callId);
        emit(SseStreamEvent.TOOL_CALL, data);
        return callId;
    }

    /**
     * 下发工具调用结果事件。
     *
     * @param tool      工具名
     * @param callId    toolCall 返回的调用 ID（可空）
     * @param result    结果摘要
     * @param latencyMs 耗时
     */
    public void toolResult(String tool, String callId, String result, long latencyMs) {
        if (!toolEventsEnabled || finished.get() || cancelled.get()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", tool);
        data.put("result", result);
        data.put("callId", callId);
        data.put("latencyMs", Math.max(0L, latencyMs));
        emit(SseStreamEvent.TOOL_RESULT, data);
    }

    /**
     * 下发工具调用明细事件（P30）。
     * 与 tool_call/tool_result 分离：明细帧携带入参/出参摘要，默认关闭以控流量。
     *
     * @param tool          工具名
     * @param callId        调用 ID（可空）
     * @param argsSummary   入参摘要
     * @param resultSummary 出参摘要
     * @param latencyMs     耗时
     */
    public void toolDetail(String tool, String callId, String argsSummary, String resultSummary, long latencyMs) {
        if (!toolDetailEnabled || finished.get() || cancelled.get()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", tool);
        data.put("callId", callId);
        data.put("args", argsSummary);
        data.put("result", resultSummary);
        data.put("latencyMs", Math.max(0L, latencyMs));
        emit(SseStreamEvent.TOOL_DETAIL, data);
    }

    /**
     * 正常结束：先下发 completion，再回调监听器（会话落库/审计）。
     *
     * @param reply    累计全文
     * @param usage    token 用量（可空）
     * @param duration 总耗时
     * @return 是否由本次调用完成终态
     */
    public boolean complete(String reply, Map<String, Object> usage, long duration) {
        if (cancelled.get() || !finished.compareAndSet(false, true)) {
            return false;
        }
        String text = reply == null ? "" : reply;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reply", text);
        data.put("chars", text.length());
        data.put("durationMs", Math.max(0L, duration));
        data.put("tokens", usage == null ? Map.of() : usage);
        emit(SseStreamEvent.COMPLETION, data);
        try {
            listener.onCompleted(this, text, usage, duration);
        } catch (RuntimeException ex) {
            log.warn("[SseStream] 完成回调异常（不影响已推送报文） streamId={} err={}: {}", streamId,
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
        return true;
    }

    /**
     * 异常结束：下发 error（P14 code），再回调监听器。
     *
     * @param code  P14 统一码
     * @param error 原始异常
     * @return 是否由本次调用终止
     */
    public boolean fail(AiErrorCodeEnum code, Throwable error) {
        if (cancelled.get() || !finished.compareAndSet(false, true)) {
            return false;
        }
        AiErrorCodeEnum actual = code == null ? AiErrorCodeEnum.MODEL_UNKNOWN : code;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("category", actual.getCategory());
        data.put("retryable", actual.isRetryable());
        data.put("alertLevel", actual.getAlertLevel());
        if (error != null && error.getMessage() != null) {
            String detail = error.getMessage();
            data.put("detail", detail.length() <= 240 ? detail : detail.substring(0, 240));
        }
        emitError(actual.getCode(), actual.getType(), actual.getMessage(), data);
        try {
            listener.onFailed(this, actual, error);
        } catch (RuntimeException ex) {
            log.warn("[SseStream] 失败回调异常 streamId={} err={}: {}", streamId, ex.getClass().getSimpleName(),
                    ex.getMessage());
        }
        return true;
    }

    /**
     * 客户端断连/超时取消：取消底层订阅，不写会话。
     *
     * @param reason 原因
     * @return true=本次真正取消；false=已终态或重复调用
     */
    public boolean cancel(String reason) {
        if (finished.get() || !cancelled.compareAndSet(false, true)) {
            return false;
        }
        finished.set(true);
        StreamCancellation c = cancellation;
        if (c != null) {
            try {
                c.cancel();
            } catch (RuntimeException ex) {
                log.warn("[SseStream] 取消底层订阅失败 streamId={} err={}: {}", streamId,
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        log.info("[SseStream] 流已取消 streamId={} traceId={} reason={} elapsedMs={}", streamId, traceId, reason,
                System.currentTimeMillis() - startedAt);
        try {
            listener.onCancelled(this, reason);
        } catch (RuntimeException ex) {
            log.warn("[SseStream] 取消回调异常 streamId={} err={}: {}", streamId, ex.getClass().getSimpleName(),
                    ex.getMessage());
        }
        return true;
    }

    /**
     * 绑定底层取消句柄（处理「先断连、后拿到句柄」竞态）。
     *
     * @param streamCancellation 取消句柄
     */
    public void bind(StreamCancellation streamCancellation) {
        if (streamCancellation == null) {
            return;
        }
        this.cancellation = streamCancellation;
        if (cancelled.get()) {
            try {
                streamCancellation.cancel();
            } catch (RuntimeException ex) {
                log.warn("[SseStream] 取消竞态处理失败 streamId={} err={}", streamId, ex.getMessage());
            }
        }
    }

    /**
     * 是否已取消。
     *
     * @return true=已取消
     */
    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * 是否已终态（完成/失败/取消）。
     *
     * @return true=终态
     */
    public boolean isFinished() {
        return finished.get();
    }

    /**
     * 流 ID。
     *
     * @return 流 ID
     */
    public String streamId() {
        return streamId;
    }

    /**
     * 链路 ID。
     *
     * @return traceId
     */
    public String traceId() {
        return traceId;
    }

    /**
     * 会话 ID。
     *
     * @return sessionId
     */
    public Long sessionId() {
        return sessionId;
    }

    /**
     * 开始时间戳。
     *
     * @return 毫秒
     */
    public long startedAt() {
        return startedAt;
    }

    /**
     * 运行态视图（运维/单测）。
     *
     * @return Map
     */
    public Map<String, Object> view() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("streamId", streamId);
        map.put("traceId", traceId);
        map.put("sessionId", sessionId);
        map.put("seq", seq.get());
        map.put("cancelled", cancelled.get());
        map.put("finished", finished.get());
        map.put("elapsedMs", System.currentTimeMillis() - startedAt);
        return map;
    }

    private void emitError(int code, String type, String message, Map<String, Object> data) {
        emitPacket(SseStreamPacket.error(traceId, sessionId, seq.incrementAndGet(), code, type, message, data));
    }

    private void emit(SseStreamEvent event, Map<String, Object> data) {
        emitPacket(SseStreamPacket.of(event, traceId, sessionId, seq.incrementAndGet(), data));
    }

    private void emitPacket(SseStreamPacket packet) {
        try {
            sink.emit(packet);
        } catch (RuntimeException ex) {
            log.warn("[SseStream] 报文写出失败（等待断连处理回收） streamId={} event={} err={}: {}", streamId,
                    packet.getEvent(), ex.getClass().getSimpleName(), ex.getMessage());
        }
    }
}
