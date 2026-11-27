package com.rag.gateway.ops;

import com.alibaba.cloud.nacos.registry.NacosAutoServiceRegistration;
import com.rag.gateway.slo.SloThreadPoolManager;
import com.rag.gateway.slo.SlowQuerySampler;
import com.rag.gateway.stream.GracefulSseRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ============================================================================
 * P32 优雅停机管理器 GracefulShutdownManager
 * ----------------------------------------------------------------------------
 * 触发来源：
 *   - 容器 docker stop → SIGTERM → JVM shutdown hook → Spring 关闭 → @PreDestroy；
 *   - 开发环境 POST /api/ops/deploy/drain（内部令牌）主动触发（模拟同一流程）。
 *
 * 停机顺序（每步记录耗时，整体受 drainTimeoutSeconds 约束）：
 *   1. 置 draining：网关过滤器拒绝新请求，SSE 拒绝新连接；
 *   2. 向全部活跃 SSE 连接推送 completion(finishReason=server_shutdown) 并完成；
 *   3. 停止 RabbitMQ 监听容器（不再消费新消息，在途消息处理完）；
 *   4. 关闭 SLO 线程池与慢查询采样线程池；
 *   5. 主动注销 Nacos 实例；
 *   6. 等待剩余活跃连接收敛，超时强制结束。
 *
 * 关闭 rag.deploy.graceful-shutdown.enabled=false → 完全回退 Spring 默认停机。
 * ============================================================================
 */
@Slf4j
@Component
public class GracefulShutdownManager {

    public enum State {
        /** 正常服务。 */
        RUNNING,
        /** 正在排空。 */
        DRAINING,
        /** 已结束。 */
        TERMINATED
    }

    private final DeployProperties props;
    private final GracefulSseRegistry sseRegistry;
    private final ApplicationContext context;
    private final ObjectProvider<RabbitListenerEndpointRegistry> rabbitRegistry;
    private final ObjectProvider<SloThreadPoolManager> sloPools;
    private final ObjectProvider<SlowQuerySampler> slowSampler;
    private final ObjectProvider<NacosAutoServiceRegistration> nacosRegistration;

    private volatile Runnable exitAction = () -> System.exit(0);

    private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);
    private final AtomicBoolean triggered = new AtomicBoolean(false);
    private final List<Map<String, Object>> steps = Collections.synchronizedList(new ArrayList<>());

    private volatile long startedAtEpochMs;
    private volatile long finishedAtEpochMs;

    public GracefulShutdownManager(DeployProperties props,
                                   GracefulSseRegistry sseRegistry,
                                   ApplicationContext context,
                                   ObjectProvider<RabbitListenerEndpointRegistry> rabbitRegistry,
                                   ObjectProvider<SloThreadPoolManager> sloPools,
                                   ObjectProvider<SlowQuerySampler> slowSampler,
                                   ObjectProvider<NacosAutoServiceRegistration> nacosRegistration) {
        this.props = props;
        this.sseRegistry = sseRegistry;
        this.context = context;
        this.rabbitRegistry = rabbitRegistry;
        this.sloPools = sloPools;
        this.slowSampler = slowSampler;
        this.nacosRegistration = nacosRegistration;
    }

    /**
     * 是否正在停机（过滤器用于拒绝新请求）。
     *
     * @return true=停机中
     */
    public boolean isDraining() {
        return state.get() != State.RUNNING;
    }

    /**
     * 是否已完成停机（用于 SmartLifecycle 与 @PreDestroy 去重）。
     *
     * @return true=已结束
     */
    public boolean isTerminated() {
        return state.get() == State.TERMINATED;
    }

    /**
     * 异步触发停机并关闭 Spring 上下文（运维接口用）。
     *
     * @param source 触发来源，仅用于日志
     * @return true=本次触发成功；false=已停机或开关关闭
     */
    public boolean triggerAsync(String source) {
        if (!props.getGracefulShutdown().isEnabled()) {
            log.warn("[deploy] 优雅停机已关闭，忽略触发 source={}", source);
            return false;
        }
        if (!triggered.compareAndSet(false, true)) {
            log.info("[deploy] 停机流程已在进行中，忽略重复触发 source={}", source);
            return false;
        }
        state.set(State.DRAINING);
        startedAtEpochMs = System.currentTimeMillis();
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            doShutdown(source, true);
        }, "rag-graceful-shutdown");
        thread.setDaemon(false);
        thread.start();
        return true;
    }

    /**
     * JVM/容器停机回调（@PreDestroy 由 Spring 上下文关闭触发）。
     */
    @PreDestroy
    public void onContextClose() {
        if (!props.getGracefulShutdown().isEnabled()) {
            log.info("[deploy] 优雅停机开关关闭，走 Spring 默认关闭流程");
            return;
        }
        if (state.get() == State.TERMINATED) {
            return;
        }
        state.set(State.DRAINING);
        if (startedAtEpochMs == 0) {
            startedAtEpochMs = System.currentTimeMillis();
        }
        doShutdown("jvm-shutdown", false);
    }

    /**
     * 执行排空（测试可直接调用，避免依赖真实容器信号）。
     *
     * @param source       来源
     * @param closeContext 结束后是否关闭 Spring 上下文并退出进程
     */
    void doShutdown(String source, boolean closeContext) {
        if (state.get() == State.TERMINATED) {
            log.debug("[deploy] 停机流程已结束，跳过重复执行 source={}", source);
            return;
        }
        state.set(State.DRAINING);
        if (startedAtEpochMs == 0) {
            startedAtEpochMs = System.currentTimeMillis();
        }
        long start = System.currentTimeMillis();
        long deadline = start + Math.max(1, props.getGracefulShutdown().getDrainTimeoutSeconds()) * 1000L;
        log.info("[deploy] 优雅停机开始 source={} activeSse={} timeout={}s", source, sseRegistry.activeCount(),
                props.getGracefulShutdown().getDrainTimeoutSeconds());
        try {
            long stepStart = System.currentTimeMillis();
            int active = sseRegistry.beginShutdown();
            record("stop-new-sse", stepStart, "activeBefore=" + active);

            stepStart = System.currentTimeMillis();
            int drained = sseRegistry.drain(props.getGracefulShutdown().getSseCloseTimeoutMs());
            record("drain-sse", stepStart, "closed=" + drained);

            stepStart = System.currentTimeMillis();
            stopRabbit();
            record("stop-mq-consumers", stepStart, "ok");

            stepStart = System.currentTimeMillis();
            stopPools();
            record("stop-thread-pools", stepStart, "ok");

            stepStart = System.currentTimeMillis();
            deregisterNacos();
            record("deregister-nacos", stepStart, "ok");

            stepStart = System.currentTimeMillis();
            awaitConnections(deadline);
            record("drain-inflight", stepStart, "activeLeft=" + sseRegistry.activeCount());
        } catch (RuntimeException ex) {
            log.warn("[deploy] 停机流程异常: {}", ex.getMessage(), ex);
            record("error", start, ex.getClass().getSimpleName() + ": " + ex.getMessage());
        } finally {
            finishedAtEpochMs = System.currentTimeMillis();
            state.set(State.TERMINATED);
            log.info("[deploy] 优雅停机完成 source={} costMs={} steps={}", source,
                    finishedAtEpochMs - start, steps);
            if (closeContext) {
                if (context instanceof ConfigurableApplicationContext configurable) {
                    configurable.close();
                }
                exitAction.run();
            }
        }
    }

    /** 测试钩子：替换进程退出动作，避免单测 JVM 被 System.exit 终止。 */
    void setExitAction(Runnable action) {
        this.exitAction = action == null ? () -> { } : action;
    }

    private void stopRabbit() {
        RabbitListenerEndpointRegistry registry = rabbitRegistry.getIfAvailable();
        if (registry == null) {
            log.debug("[deploy] 无 RabbitListenerEndpointRegistry，跳过 MQ 停止");
            return;
        }
        registry.stop();
    }

    private void stopPools() {
        SloThreadPoolManager pools = sloPools.getIfAvailable();
        if (pools != null) {
            pools.shutdown();
            log.info("[deploy] SLO 线程池已关闭");
        }
        SlowQuerySampler sampler = slowSampler.getIfAvailable();
        if (sampler != null) {
            sampler.shutdown();
            log.info("[deploy] 慢查询采样线程池已关闭");
        }
        long waitMs = Math.max(0L, props.getGracefulShutdown().getPoolTerminateTimeoutMs());
        if (waitMs > 0) {
            sleepQuietly(Math.min(waitMs, 500L));
        }
    }

    private void deregisterNacos() {
        if (!props.getGracefulShutdown().isDeregister()) {
            return;
        }
        NacosAutoServiceRegistration registration = nacosRegistration.getIfAvailable();
        if (registration == null) {
            log.debug("[deploy] 无 NacosAutoServiceRegistration，跳过注销");
            return;
        }
        try {
            registration.stop();
            log.info("[deploy] Nacos 实例已注销");
        } catch (RuntimeException ex) {
            log.warn("[deploy] Nacos 注销失败: {}", ex.getMessage());
        }
    }

    private void awaitConnections(long deadline) {
        while (System.currentTimeMillis() < deadline && sseRegistry.activeCount() > 0) {
            sleepQuietly(50L);
        }
        if (sseRegistry.activeCount() > 0) {
            log.warn("[deploy] 排空超时，仍有 {} 个 SSE 连接未关闭，强制结束", sseRegistry.activeCount());
        }
    }

    private void record(String name, long stepStart, String detail) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("name", name);
        step.put("costMs", System.currentTimeMillis() - stepStart);
        step.put("detail", detail);
        steps.add(step);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 停机运行态。
     *
     * @return {enabled,state,startedAt,finishedAt,durationMs,activeSse,steps}
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", props.getGracefulShutdown().isEnabled());
        map.put("state", state.get().name());
        map.put("startedAt", startedAtEpochMs == 0 ? null : Instant.ofEpochMilli(startedAtEpochMs).toString());
        map.put("finishedAt", finishedAtEpochMs == 0 ? null : Instant.ofEpochMilli(finishedAtEpochMs).toString());
        map.put("durationMs", startedAtEpochMs == 0 ? 0 : (finishedAtEpochMs == 0
                ? System.currentTimeMillis() - startedAtEpochMs : finishedAtEpochMs - startedAtEpochMs));
        map.put("activeSse", sseRegistry.activeCount());
        map.put("steps", new ArrayList<>(steps));
        return map;
    }
}
