package com.rag.gateway.stream;

import com.rag.agent.toolkit.audit.StreamAuditEvent;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.session.SessionManager;
import com.rag.agent.toolkit.session.SessionStreamWriter;
import com.rag.bridge.langchain4j.config.BridgeProperties;
import com.rag.bridge.langchain4j.stream.SseAgentStreamAdapter;
import com.rag.bridge.langchain4j.stream.SseStreamHandle;
import com.rag.bridge.langchain4j.stream.SseStreamListener;
import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamRequest;
import com.rag.bridge.langchain4j.stream.SseStreamSink;
import com.rag.bridge.langchain4j.stream.StreamProperties;
import com.rag.common.error.AiErrorCodeEnum;
import com.rag.gateway.tenant.MaskingSseSink;
import com.rag.common.error.AiErrorCodeMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ============================================================================
 * P15 流式编排服务 AgentStreamService
 * ----------------------------------------------------------------------------
 * 职责（gateway 作为组合层，同时依赖 ai-bridge 与 agent-toolkit）：
 *   1. 校验会话归属并加载历史上下文，写入本轮 USER 消息；
 *   2. 调用桥接层 SseAgentStreamAdapter 启动标准 SSE 流；
 *   3. 监听流终态：completed → 写 AI 消息 + 审计 STREAM_COMPLETED；
 *      failed → 不写 AI 消息 + 审计 STREAM_FAILED；cancelled → 不写 + STREAM_INTERRUPTED；
 *   4. 绑定 SseEmitter 断连回调，断连即取消底层推理（门禁③）。
 *
 * 线程：不新建线程池；模型回调运行在 Spring AI/Reactor 调度线程，会话异步落库复用 P12 线程池。
 * ============================================================================
 */
@Service
public class AgentStreamService {

    private static final Logger log = LoggerFactory.getLogger(AgentStreamService.class);

    private final ObjectProvider<SseAgentStreamAdapter> adapters;

    private final ObjectProvider<StreamingChatModel> streamingModels;

    private final ObjectProvider<BridgeProperties> bridgeProperties;

    private final SessionManager sessions;

    private final SessionStreamWriter writer;

    private final ObjectProvider<ToolAuditService> audits;

    private final SseDisconnectHandler disconnectHandler = new SseDisconnectHandler();

    private final StreamProperties streamProperties;

    /** P16 调试观测记录器（内存旁路，关闭时 wrap 原样返回）。 */
    private final StreamDebugRecorder debugRecorder;

    /** P32 活跃 SSE 注册表（停机排空/拒绝新流）。 */
    private final GracefulSseRegistry sessionRegistry;

    /**
     * 构造服务。
     *
     * @param adapters        流式适配器（关闭开关时为空）
     * @param streamingModels 桥接流式模型
     * @param bridgeProperties 桥接参数（meta 展示）
     * @param sessions        P13 会话管理器
     * @param writer          P15 流式写入策略
     * @param audits          P12 审计服务
     * @param streamProperties 流式配置
     * @param debugRecorder   P16 调试观测记录器
     */
    public AgentStreamService(ObjectProvider<SseAgentStreamAdapter> adapters,
                              ObjectProvider<StreamingChatModel> streamingModels,
                              ObjectProvider<BridgeProperties> bridgeProperties,
                              SessionManager sessions, SessionStreamWriter writer,
                              ObjectProvider<ToolAuditService> audits, StreamProperties streamProperties,
                              StreamDebugRecorder debugRecorder, GracefulSseRegistry sessionRegistry) {
        this.adapters = adapters;
        this.streamingModels = streamingModels;
        this.bridgeProperties = bridgeProperties;
        this.sessions = sessions;
        this.writer = writer;
        this.audits = audits;
        this.streamProperties = streamProperties;
        this.debugRecorder = debugRecorder;
        this.sessionRegistry = sessionRegistry;
    }

    /**
     * 创建 SSE 连接并启动流。
     *
     * @param userId    当前用户
     * @param sessionId 会话 ID
     * @param query     用户问题
     * @return SseEmitter
     */
    /**
     * 总开关关闭时返回一个只含 error 事件的短连接（保持 SSE 语义，前端统一按 event 解析）。
     *
     * @param reason 关闭原因
     * @return 已完成的 SSE 连接
     */
    public SseEmitter reject(String reason) {
        SseEmitter emitter = new SseEmitter(5000L);
        SseEmitterSink sink = new SseEmitterSink(emitter);
        String traceId = "sse-off-" + Long.toHexString(System.nanoTime());
        try {
            sink.emit(SseStreamPacket.error(traceId, null, 1, AiErrorCodeEnum.PARAM_INVALID.getCode(),
                    AiErrorCodeEnum.PARAM_INVALID.getType(), reason, Map.of("fallback", "/api/chat/stream")));
            emitter.complete();
        } catch (RuntimeException ex) {
            log.debug("[SseStream] 关闭开关的拒绝事件写出失败: {}", ex.getMessage());
        }
        return emitter;
    }

    public SseEmitter open(String userId, Long sessionId, String query) {
        if (sessionRegistry.isDraining()) {
            return reject("服务正在优雅停机，SSE 连接已拒绝");
        }
        SseEmitter emitter = new SseEmitter(streamProperties.clampedSseTimeoutSeconds() * 1000L);
        SseAgentStreamAdapter adapter = adapters.getIfAvailable();
        SseStreamSink sink = new MaskingSseSink(new SseEmitterSink(emitter));
        String traceId = traceId();
        // P16：调试面板开启时以装饰器记录每条报文的 seq/间隔/字数（关闭时原样返回，零开销）
        SseStreamSink out = sessionRegistry.register(traceId, sessionId, userId, emitter,
                debugRecorder.wrap(traceId, sessionId, userId, query, sink));
        AtomicReference<SseStreamHandle> handleRef = new AtomicReference<>();
        AtomicBoolean earlyCancel = new AtomicBoolean(false);
        disconnectHandler.attach(emitter, () -> {
            SseStreamHandle handle = handleRef.get();
            if (handle == null) {
                earlyCancel.set(true);
                return null;
            }
            return handle;
        });
        if (adapter == null) {
            emitPreflightError(out, traceId, sessionId, AiErrorCodeEnum.MODEL_UNAVAILABLE,
                    "标准化流式已关闭（ai.agent.stream.enabled=false）");
            emitter.complete();
            return emitter;
        }
        List<ChatMessage> messages;
        try {
            messages = new ArrayList<>(sessions.loadChatMessages(sessionId, userId, false));
            writer.begin(sessionId, userId, query);
        } catch (RuntimeException ex) {
            AiErrorCodeEnum code = preflightCode(ex);
            log.warn("[SseStream] 流式前置校验失败 traceId={} session={} user={} code={} err={}: {}", traceId,
                    sessionId, userId, code.getCode(), ex.getClass().getSimpleName(), ex.getMessage());
            emitPreflightError(out, traceId, sessionId, code, ex.getMessage());
            emitter.complete();
            return emitter;
        }
        messages.add(UserMessage.from(query == null ? "" : query));
        publish(StreamAuditEvent.started(traceId, sessionId, userId, query));
        SseStreamHandle handle = adapter.start(new SseStreamRequest(traceId, sessionId, messages, meta()),
                streamingModels.getIfAvailable(), listener(userId, sessionId, query, traceId, emitter), out);
        handleRef.set(handle);
        if (earlyCancel.get()) {
            handle.cancel("客户端提前断开");
        }
        return emitter;
    }

    /**
     * 流式运行态（适配器 + 会话写入策略）。
     *
     * @return Map
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        SseAgentStreamAdapter adapter = adapters.getIfAvailable();
        map.put("adapter", adapter == null ? null : adapter.status());
        map.put("sessionWriter", writer.status());
        map.put("cancellations", disconnectHandler.cancellations());
        ToolAuditService audit = audits.getIfAvailable();
        map.put("auditStream", audit == null ? null : audit.status().get("stream"));
        return map;
    }

    private SseStreamListener listener(String userId, Long sessionId, String query, String traceId,
                                       SseEmitter emitter) {
        return new SseStreamListener() {
            @Override
            public void onCompleted(SseStreamHandle handle, String reply, Map<String, Object> usage, long duration) {
                writer.commit(sessionId, userId, reply);
                debugRecorder.noteAudit(traceId, "COMPLETED", "replyChars=" + (reply == null ? 0 : reply.length()));
                publish(StreamAuditEvent.completed(traceId, sessionId, userId, query, reply, duration));
                completeQuietly(emitter, "completed");
            }

            @Override
            public void onFailed(SseStreamHandle handle, AiErrorCodeEnum code, Throwable error) {
                writer.abort(sessionId, "流失败: " + code.getType());
                debugRecorder.noteAudit(traceId, "FAILED", code.getCode() + "/" + code.getType());
                publish(StreamAuditEvent.failed(traceId, sessionId, userId, query, null, code.getCode(),
                        code.getMessage() + (error == null ? "" : " (" + error.getMessage() + ")"), elapsed(handle)));
                completeQuietly(emitter, "failed");
            }

            @Override
            public void onCancelled(SseStreamHandle handle, String reason) {
                writer.abort(sessionId, "客户端中断: " + reason);
                debugRecorder.noteAudit(traceId, "INTERRUPTED", reason);
                publish(StreamAuditEvent.interrupted(traceId, sessionId, userId, query, null, reason,
                        elapsed(handle)));
                completeQuietly(emitter, "cancelled");
            }
        };
    }

    private Map<String, Object> meta() {
        Map<String, Object> meta = new LinkedHashMap<>();
        BridgeProperties props = bridgeProperties.getIfAvailable();
        if (props != null) {
            meta.put("model", props.getModel().getName());
            meta.put("temperature", props.getModel().getTemperature());
            meta.put("topP", props.getModel().getTopP());
            meta.put("maxTokens", props.getModel().getMaxTokens());
        }
        meta.put("streamId", "pending");
        return meta;
    }

    private void emitPreflightError(SseStreamSink sink, String traceId, Long sessionId, AiErrorCodeEnum code,
                                    String detail) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("category", code.getCategory());
        data.put("retryable", code.isRetryable());
        data.put("alertLevel", code.getAlertLevel());
        if (detail != null) {
            data.put("detail", detail.length() <= 240 ? detail : detail.substring(0, 240));
        }
        try {
            sink.emit(SseStreamPacket.error(traceId, sessionId, 1L, code.getCode(), code.getType(),
                    code.getMessage(), data));
        } catch (RuntimeException ex) {
            log.warn("[SseStream] 前置错误下发失败 traceId={} err={}", traceId, ex.getMessage());
        }
    }

    private AiErrorCodeEnum preflightCode(RuntimeException ex) {
        String name = ex.getClass().getSimpleName();
        String message = ex.getMessage() == null ? "" : ex.getMessage();
        if (name.contains("AccessDenied") || message.contains("无权")) {
            return AiErrorCodeEnum.SESSION_FORBIDDEN;
        }
        if (message.contains("不存在") || message.contains("已过期") || message.contains("已删除")) {
            return AiErrorCodeEnum.SESSION_NOT_FOUND;
        }
        return AiErrorCodeMapper.classify(ex);
    }

    private void publish(StreamAuditEvent event) {
        ToolAuditService audit = audits.getIfAvailable();
        if (audit != null) {
            audit.publishStream(event);
        }
    }

    private static long elapsed(SseStreamHandle handle) {
        return handle == null ? 0L : System.currentTimeMillis() - handle.startedAt();
    }

    private static void completeQuietly(SseEmitter emitter, String phase) {
        try {
            emitter.complete();
        } catch (RuntimeException ex) {
            log.debug("[SseStream] emitter 完成忽略 phase={} err={}", phase, ex.getMessage());
        }
    }

    private static String traceId() {
        String traceId = MDC.get("traceId");
        return traceId == null || traceId.isBlank() ? "sse-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : traceId;
    }
}