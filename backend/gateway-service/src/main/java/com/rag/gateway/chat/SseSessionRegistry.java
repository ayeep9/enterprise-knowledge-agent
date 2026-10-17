package com.rag.gateway.chat;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * P5-A gateway SSE 长连接生命周期管理
 * ----------------------------------------------------------------------------
 * 用 ConcurrentHashMap 跟踪每个 emitterId→SseEmitter；客户端断开/完成/超时时移除，
 * 提供 activeCount() 供监控与「连接泄漏」测试断言（断开后必须回落到 0）。
 * 防泄漏：SseEmitter 的 onCompletion/onTimeout/onError 统一调用 unregister。
 */
@Slf4j
@Component
public class SseSessionRegistry {

    /** 当前活跃 SSE 连接（emitterId → emitter） */
    private final ConcurrentHashMap<String, SseEmitter> active = new ConcurrentHashMap<>();

    /**
     * 注册一个新 SSE 连接，并挂好生命周期回调（完成/超时/错误即摘除）。
     *
     * @param emitterId 连接唯一 id（traceId）
     * @param emitter   SseEmitter
     */
    public void register(String emitterId, SseEmitter emitter) {
        active.put(emitterId, emitter);
        emitter.onCompletion(() -> unregister(emitterId));
        emitter.onTimeout(() -> {
            log.warn("[SseRegistry] 连接超时清理 emitterId={}", emitterId);
            emitter.complete();
            unregister(emitterId);
        });
        emitter.onError(e -> unregister(emitterId));
        log.info("[SseRegistry] 注册连接 emitterId={}, active={}", emitterId, active.size());
    }

    /** 摘除连接（完成/断开/超时统一入口）。 */
    public void unregister(String emitterId) {
        SseEmitter removed = active.remove(emitterId);
        if (removed != null) {
            log.info("[SseRegistry] 摘除连接 emitterId={}, active={}", emitterId, active.size());
        }
    }

    /** 当前活跃连接数（泄漏测试/监控断言用）。 */
    public int activeCount() {
        return active.size();
    }
}
