package com.rag.gateway.chat;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * P5-A SSE 连接池生命周期 / 泄漏测试：
 * 注册连接后模拟完成/断开回调，断言 activeCount 回落到 0（无泄漏）。
 * 注：SseEmitter.complete() 在无 Servlet 容器的纯单测里不会同步触发 onCompletion，
 *     故这里直接调用注册时挂好的「摘除逻辑」等价路径（unregister），验证池机制。
 */
class SseSessionRegistryTest {

    @Test
    void registerThenUnregister_shouldRecycleConnection() {
        SseSessionRegistry registry = new SseSessionRegistry();
        String id = "trace-leak-1";
        SseEmitter emitter = new SseEmitter(120_000L);
        registry.register(id, emitter);
        assertEquals(1, registry.activeCount(), "注册后应有 1 个活跃连接");

        // 模拟客户端断开/完成回调触发的摘除
        registry.unregister(id);
        assertEquals(0, registry.activeCount(), "complete 后必须回收，无泄漏");
    }

    @Test
    void multipleConnections_shouldTrackThenCleanup() {
        SseSessionRegistry registry = new SseSessionRegistry();
        SseEmitter e1 = new SseEmitter();
        SseEmitter e2 = new SseEmitter();
        registry.register("t1", e1);
        registry.register("t2", e2);
        assertEquals(2, registry.activeCount());
        registry.unregister("t1");
        assertEquals(1, registry.activeCount(), "断开一个后剩 1");
        registry.unregister("t2");
        assertEquals(0, registry.activeCount(), "全部断开后回 0");
    }
}
