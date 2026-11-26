package com.rag.gateway.chat;

import com.rag.common.sse.StreamEventType;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantHeaders;
import com.rag.gateway.tenant.StreamingMaskSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ============================================================================
 * P5-A gateway→agent 流式转发通道（WebClient Streaming，不用 OpenFeign）
 * ----------------------------------------------------------------------------
 * 为什么不用 Feign：Feign 面向一次性请求/响应，不适合承载长 SSE 流；WebClient 原生
 *   消费 text/event-stream（Flux<ServerSentEvent>），逐事件转发给前端 SseEmitter。
 * agent 不对外暴露 SSE：本通道打内部地址 agentBaseUrl + /internal/chat/stream，带 X-Internal-Token。
 * 事件转发：逐 event 同名转发（step/delta/done），done 事件额外抓 data 供 gateway 收尾落库。
 */
@Slf4j
@Component
public class RemoteChatStreamClient {

    private final SseProperties props;
    private final WebClient webClient;
    /** P30：done 事件解析（抓 reply 供 gateway 落库；转发给前端的是脱敏副本） */
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper =
            new com.fasterxml.jackson.databind.ObjectMapper();
    /** 转发线程（WebClient 响应式结果在独立线程转发给阻塞式 SseEmitter） */
    private final ExecutorService forwardExecutor = Executors.newCachedThreadPool();

    public RemoteChatStreamClient(SseProperties props) {
        this.props = props;
        // WebClient 版本随 spring-boot-starter-webflux（Boot 3.5.3 管理）；不切 WebFlux 运行时
        this.webClient = WebClient.builder().baseUrl(props.getAgentBaseUrl()).build();
    }

    /**
     * 订阅 agent 内部流并逐事件转发给前端 SseEmitter。
     *
     * @param ctx       流式上下文（traceId 作 emitterId）
     * @param body      发给 agent 的请求体（traceId/sessionId/userId/message/visibleDocIds）
     * @param emitter   前端 SseEmitter
     * @param onDone    done 事件回调（gateway 用其 reply 落 assistant 消息 + 记指标）
     */
    public void forward(ChatService.StreamCtx ctx, Map<String, Object> body,
                        SseEmitter emitter, java.util.function.Consumer<Map<String, Object>> onDone) {
        // P30：ThreadLocal 不跨线程，进入线程池前先捕获租户与脱敏开关
        String tenantId = TenantContext.currentTenant();
        boolean maskOn = TenantContext.isDesensitizeEnabled();
        forwardExecutor.submit(() -> {
            AtomicReference<Map<String, Object>> doneData = new AtomicReference<>(new LinkedHashMap<>());
            try {
                Flux<ServerSentEvent<String>> flux = webClient.post()
                        .uri("/internal/chat/stream")
                        .header("X-Internal-Token", props.getInternalToken())
                        .header(TenantHeaders.HEADER, tenantId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(body)
                        .retrieve()
                        .bodyToFlux(new org.springframework.core.ParameterizedTypeReference<ServerSentEvent<String>>() {});

                // P30：逐事件脱敏——delta 走边界安全缓冲（token 可能切断手机号），
                // done/step 整串掩码；done 载荷先用未脱敏原文抓取，保证 DB 落库仍是明文。
                StreamingMaskSupport mask = new StreamingMaskSupport(maskOn);
                flux.subscribe(
                        sse -> {
                            String name = sse.event() == null ? StreamEventType.DELTA.eventName() : sse.event();
                            String data = sse.data();
                            try {
                                // 结束标记原样透传
                                if (StreamEventType.DONE_MARKER.eventName().equals(data)) {
                                    emitter.send("[DONE]");
                                    return;
                                }
                                if (StreamEventType.DELTA.eventName().equals(name) && data != null) {
                                    String masked = maskDelta(mask, data);
                                    if (masked == null) {
                                        return; // 正文仍被扣留（可能是不完整手机号），暂不下发
                                    }
                                    emitter.send(SseEmitter.event().name(name).data(masked));
                                    return;
                                }
                                if (StreamEventType.DONE.eventName().equals(name) && data != null) {
                                    // 先把扣留的尾巴补发，避免丢字
                                    String tail = mask.flush();
                                    if (!tail.isEmpty()) {
                                        emitter.send(SseEmitter.event().name(StreamEventType.DELTA.eventName())
                                                .data(objectMapper.writeValueAsString(Map.of("text", tail))));
                                    }
                                    // 抓 done 载荷（agent 返回 JSON 字符串，gateway 收尾用）
                                    try {
                                        @SuppressWarnings("unchecked")
                                        Map<String, Object> m = objectMapper.readValue(data, Map.class);
                                        doneData.set(m);
                                    } catch (Exception ignore) {
                                        // 解析失败不阻断转发
                                    }
                                    emitter.send(SseEmitter.event().name(name)
                                            .data(mask.maskText(data)));
                                    return;
                                }
                                emitter.send(SseEmitter.event().name(name)
                                        .data(mask.maskText(data)));
                            } catch (Exception e) {
                                // 前端断开：结束转发
                                log.info("[RemoteStream] 转发中断（前端可能已断开）traceId={}", ctx.traceId());
                                emitter.complete();
                            }
                        },
                        err -> {
                            log.error("[RemoteStream] agent 流异常 traceId={}", ctx.traceId(), err);
                            try {
                                emitter.send(SseEmitter.event().name(StreamEventType.DONE.eventName())
                                        .data(Map.of("error", err.getMessage())));
                            } catch (Exception ignored) {
                            }
                            emitter.complete();
                        },
                        () -> {
                            try {
                                onDone.accept(doneData.get());
                            } catch (Exception e) {
                                log.error("[RemoteStream] 收尾失败 traceId={}", ctx.traceId(), e);
                            }
                            emitter.complete();
                        });
            } catch (Exception e) {
                log.error("[RemoteStream] 发起 agent 流失败 traceId={}", ctx.traceId(), e);
                try {
                    emitter.send(SseEmitter.event().name(StreamEventType.DONE.eventName())
                            .data(Map.of("error", e.getMessage())));
                } catch (Exception ignored) {
                }
                emitter.completeWithError(e);
            }
        });
    }

    /**
     * delta 事件脱敏：解析 {"text": ...}，把正文过边界安全缓冲后重新序列化。
     *
     * @param mask 本次流的缓冲（调用方保证一线程内串行使用）
     * @param data agent 下发的 delta JSON 字符串
     * @return 脱敏后的 JSON；正文仍被扣留时返回 null（本次不下发）
     * @throws Exception JSON 序列化失败
     */
    private String maskDelta(StreamingMaskSupport mask, String data) throws Exception {
        Map<String, Object> parsed;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = objectMapper.readValue(data, Map.class);
            parsed = m;
        } catch (Exception ignore) {
            // 非 JSON 正文：按纯文本处理（仍走边界安全缓冲）
            String masked = mask.accept(data);
            return masked.isEmpty() ? null : masked;
        }
        Object text = parsed.get("text");
        if (!(text instanceof String t)) {
            return mask.maskText(data);
        }
        String masked = mask.accept(t);
        if (masked.isEmpty()) {
            return null;
        }
        parsed.put("text", masked);
        return objectMapper.writeValueAsString(parsed);
    }
}
