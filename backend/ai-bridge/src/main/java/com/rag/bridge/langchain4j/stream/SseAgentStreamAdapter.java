package com.rag.bridge.langchain4j.stream;

import com.rag.common.error.AiErrorCodeEnum;
import com.rag.common.error.AiErrorCodeMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * P15 桥接层流式适配器 SseAgentStreamAdapter
 * ----------------------------------------------------------------------------
 * 把 LangChain4j StreamingChatModel 的原生回调（onPartialResponse/onCompleteResponse/
 * onError）翻译成标准 SSE 事件流：
 *   1. 先发 meta（模型参数 + 节流配置），再发起模型请求；
 *   2. 每个模型分片经 StreamThrottleHelper 合并/限速后发 chunk；
 *   3. 正常结束 flush 余量 → completion → onCompleted（会话落库/审计）；
 *   4. 异常按 P14 AiErrorCodeMapper 统一分类 → error 事件 → onFailed；
 *   5. 断连 → handle.cancel() 取消底层订阅（CancelableStreamingChatModel）→ onCancelled。
 *
 * 说明：编排层可随时调用 handle.toolCall()/toolResult() 插入工具事件（P11 工具调用链）。
 * 无独立线程池：模型流沿用 Spring AI/Reactor 的调度线程，本类不做线程切换。
 * ============================================================================
 */
public class SseAgentStreamAdapter {

    private static final Logger log = LoggerFactory.getLogger(SseAgentStreamAdapter.class);

    private final StreamProperties properties;

    private final AtomicLong streams = new AtomicLong();

    private final AtomicLong completed = new AtomicLong();

    private final AtomicLong interrupted = new AtomicLong();

    private final AtomicLong failed = new AtomicLong();

    private final AtomicLong chunks = new AtomicLong();

    private final AtomicLong toolCalls = new AtomicLong();

    /**
     * 构造适配器。
     *
     * @param properties 流式配置（Nacos 热刷新）
     */
    public SseAgentStreamAdapter(StreamProperties properties) {
        this.properties = properties;
    }

    /**
     * 启动一条标准 SSE 流。
     *
     * @param request  请求（上下文 + 元信息）
     * @param model    LangChain4j 流式模型（可空：无模型时直接 error 事件）
     * @param listener 生命周期监听（会话/审计）
     * @param sink     输出端（SseEmitter 或单测收集器）
     * @return 流句柄（可 cancel）
     */
    public SseStreamHandle start(SseStreamRequest request, StreamingChatModel model,
                                 SseStreamListener listener, SseStreamSink sink) {
        long now = System.currentTimeMillis();
        SseStreamHandle handle = new SseStreamHandle("sse-" + Long.toHexString(now) + "-"
                + Long.toHexString(System.nanoTime()), request.traceId(), request.sessionId(), sink, listener,
                properties.isToolEventsEnabled(), properties.isToolDetailEnabled(), now);
        streams.incrementAndGet();
        Map<String, Object> meta = new LinkedHashMap<>();
        if (request.meta() != null) {
            meta.putAll(request.meta());
        }
        Map<String, Object> throttle = new LinkedHashMap<>();
        throttle.put("enabled", properties.isThrottleEnabled());
        throttle.put("chunkSize", properties.clampedChunkSize());
        throttle.put("minIntervalMs", properties.clampedMinIntervalMs());
        meta.put("throttle", throttle);
        meta.put("toolEventsEnabled", properties.isToolEventsEnabled());
        meta.put("toolDetailEnabled", properties.isToolDetailEnabled());
        if (model == null) {
            meta.put("model", "none");
            handle.emitMeta(meta);
            handle.fail(AiErrorCodeEnum.MODEL_UNAVAILABLE, new IllegalStateException("流式模型未装配"));
            return handle;
        }
        meta.putIfAbsent("model", model.getClass().getSimpleName());
        handle.emitMeta(meta);

        Handler handler = new Handler(handle, model);
        ChatRequest chatRequest;
        try {
            chatRequest = ChatRequest.builder().messages(request.messages()).build();
        } catch (RuntimeException ex) {
            handler.onError(ex);
            return handle;
        }
        try {
            if (model instanceof CancelableStreamingChatModel cancelable) {
                StreamCancellation cancellation = cancelable.doChatCancelable(chatRequest, handler);
                handle.bind(cancellation);
            } else {
                model.doChat(chatRequest, handler);
            }
        } catch (RuntimeException ex) {
            handler.onError(ex);
        }
        return handle;
    }

    /**
     * 适配器运行态（/internal/agent/stream/status 使用）。
     *
     * @return Map
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", properties.isEnabled());
        map.put("throttleEnabled", properties.isThrottleEnabled());
        map.put("chunkSize", properties.clampedChunkSize());
        map.put("minIntervalMs", properties.clampedMinIntervalMs());
        map.put("sseTimeoutSeconds", properties.clampedSseTimeoutSeconds());
        map.put("toolEventsEnabled", properties.isToolEventsEnabled());
        map.put("streams", streams.get());
        map.put("completed", completed.get());
        map.put("interrupted", interrupted.get());
        map.put("failed", failed.get());
        map.put("chunks", chunks.get());
        map.put("toolCalls", toolCalls.get());
        return map;
    }

    /**
     * 流式异常统一分类（P14 码表）。
     *
     * <p>桥接层会把 Spring AI 异常包装成 LangChain4jException（P10 约定不吞错、cause 保留原始异常），
     * 直接分类只能得到 6199 MODEL_UNKNOWN。这里沿 cause 链下钻，取第一个非 6199 的语义码。
     * 另外 {@code WebClientResponseException} 的 5xx 子类 SimpleName 是 {@code InternalServerError}，
     * P14 码表按 SimpleName 判定 HTTP 类型会漏判，故补一条按全限定类名 + 消息状态码的兜底映射，
     * 使 5xx/4xx 落 6105/6102/6104/6106。</p>
     */
    static AiErrorCodeEnum classifyStreamError(Throwable error) {
        if (error == null) {
            return AiErrorCodeEnum.MODEL_UNKNOWN;
        }
        AiErrorCodeEnum direct = AiErrorCodeMapper.classify(error);
        if (direct != AiErrorCodeEnum.MODEL_UNKNOWN) {
            return direct;
        }
        Throwable cur = error;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            AiErrorCodeEnum code = AiErrorCodeMapper.classify(cur);
            if (code != AiErrorCodeEnum.MODEL_UNKNOWN) {
                return code;
            }
            AiErrorCodeEnum http = httpStatusOf(cur);
            if (http != null) {
                return http;
            }
            Throwable next = cur.getCause();
            if (next == cur) {
                break;
            }
            cur = next;
        }
        return direct;
    }

    /** HTTP 异常兜底映射：按全限定类名识别 WebClient/Http* 异常，再从消息里取 3 位状态码。 */
    private static AiErrorCodeEnum httpStatusOf(Throwable error) {
        String name = error.getClass().getName();
        if (!name.contains("WebClientResponseException") && !name.contains("HttpServerErrorException")
                && !name.contains("HttpClientErrorException")
                && !name.contains("RestClientResponseException")) {
            return null;
        }
        int status = statusCode(error.getMessage());
        if (status == 401 || status == 403) {
            return AiErrorCodeEnum.MODEL_AUTH_FAILED;
        }
        if (status == 404) {
            return AiErrorCodeEnum.MODEL_NOT_FOUND;
        }
        if (status == 429) {
            return AiErrorCodeEnum.MODEL_RATE_LIMITED;
        }
        if (status >= 500 && status <= 599) {
            return AiErrorCodeEnum.MODEL_UNAVAILABLE;
        }
        if (status >= 400 && status <= 499) {
            return AiErrorCodeEnum.MODEL_INVALID_REQUEST;
        }
        return null;
    }

    /** 从消息中提取第一个独立的 4xx/5xx 状态码（避免把 URL 端口/耗时误判）。 */
    private static int statusCode(String message) {
        if (message == null) {
            return -1;
        }
        for (int i = 0; i + 2 < message.length(); i++) {
            char a = message.charAt(i);
            char b = message.charAt(i + 1);
            char c = message.charAt(i + 2);
            if ((a == '4' || a == '5') && Character.isDigit(b) && Character.isDigit(c)) {
                boolean before = i == 0 || !Character.isDigit(message.charAt(i - 1));
                boolean after = i + 3 >= message.length() || !Character.isDigit(message.charAt(i + 3));
                if (before && after) {
                    return (a - '0') * 100 + (b - '0') * 10 + (c - '0');
                }
            }
        }
        return -1;
    }

    private final class Handler implements StreamingChatResponseHandler {

        private final SseStreamHandle handle;

        private final StreamingChatModel model;

        private final StringBuilder answer = new StringBuilder();

        private final StreamThrottleHelper throttle;

        private final long startedAt;

        private Handler(SseStreamHandle handle, StreamingChatModel model) {
            this.handle = handle;
            this.model = model;
            this.startedAt = handle.startedAt();
            this.throttle = new StreamThrottleHelper(properties.clampedChunkSize(),
                    properties.clampedMinIntervalMs(), properties.isThrottleEnabled(), startedAt);
        }

        @Override
        public void onPartialResponse(String partialResponse) {
            if (handle.isFinished() || handle.isCancelled() || partialResponse == null
                    || partialResponse.isEmpty()) {
                return;
            }
            answer.append(partialResponse);
            List<String> pieces = throttle.offer(partialResponse, System.currentTimeMillis());
            for (String piece : pieces) {
                handle.chunk(piece);
                chunks.incrementAndGet();
            }
        }

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            if (handle.isFinished() || handle.isCancelled()) {
                return;
            }
            String tail = throttle.flush(System.currentTimeMillis());
            if (!tail.isEmpty()) {
                handle.chunk(tail);
                chunks.incrementAndGet();
            }
            String reply = answer.toString();
            if (reply.isEmpty() && completeResponse != null && completeResponse.aiMessage() != null
                    && completeResponse.aiMessage().text() != null) {
                reply = completeResponse.aiMessage().text();
            }
            long duration = System.currentTimeMillis() - startedAt;
            if (handle.complete(reply, usageOf(completeResponse), duration)) {
                completed.incrementAndGet();
                log.info("[SseStream] 流完成 streamId={} traceId={} chars={} chunks={} durationMs={}",
                        handle.streamId(), handle.traceId(), reply.length(), chunks.get(), duration);
            }
        }

        @Override
        public void onError(Throwable error) {
            if (handle.isFinished() || handle.isCancelled()) {
                return;
            }
            AiErrorCodeEnum code = classifyStreamError(error);
            failed.incrementAndGet();
            log.warn("[SseStream] 流失败 streamId={} traceId={} code={} type={} err={}: {}",
                    handle.streamId(), handle.traceId(), code.getCode(), code.getType(),
                    error == null ? "null" : error.getClass().getSimpleName(),
                    error == null ? "" : error.getMessage());
            handle.fail(code, error);
        }

        private Map<String, Object> usageOf(ChatResponse response) {
            if (response == null || response.tokenUsage() == null) {
                return Map.of();
            }
            var usage = response.tokenUsage();
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("input", usage.inputTokenCount());
            map.put("output", usage.outputTokenCount());
            map.put("total", usage.totalTokenCount());
            return map;
        }
    }
}
