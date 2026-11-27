package com.rag.gateway.slo;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * ============================================================================
 * 快慢线程池管理器 SloThreadPoolManager（P31 门禁②）
 * ----------------------------------------------------------------------------
 * 两个独立池：slo-normal-* 承载正常请求，slo-slow-* 承载被 SLO 判定为慢的请求；
 * 慢池堆积只消耗慢池并发，不会挤占正常池线程。并发度、排队上限均可热调整。
 * ============================================================================
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SloThreadPoolManager {

    private final SloProperties properties;

    private final SloMetrics metrics;

    private PriorityThreadPoolExecutor normalPool;

    private PriorityThreadPoolExecutor slowPool;

    /** 初始化两个池。 */
    @PostConstruct
    public void init() {
        SloProperties.Pool cfg = properties.getPool();
        normalPool = new PriorityThreadPoolExecutor("normal", cfg.getNormalConcurrency(),
                cfg.getQueueCapacity(), cfg.getKeepAliveSeconds());
        slowPool = new PriorityThreadPoolExecutor("slow", cfg.getSlowConcurrency(),
                cfg.getQueueCapacity(), cfg.getKeepAliveSeconds());
        refresh();
        log.info("[slo] 线程池初始化完成 normal={} slow={} queue={}", cfg.getNormalConcurrency(),
                cfg.getSlowConcurrency(), cfg.getQueueCapacity());
    }

    /** 热刷新并发度/排队上限（Nacos 变更后由 SloConfigRefresher 调用）。 */
    public void refresh() {
        SloProperties.Pool cfg = properties.getPool();
        if (normalPool != null) {
            normalPool.setConcurrency(cfg.getNormalConcurrency());
            normalPool.setQueueCapacity(cfg.getQueueCapacity());
        }
        if (slowPool != null) {
            slowPool.setConcurrency(cfg.getSlowConcurrency());
            slowPool.setQueueCapacity(cfg.getQueueCapacity());
        }
        publishGauges();
    }

    /** 选择执行池。 */
    public PriorityThreadPoolExecutor pick(boolean slow) {
        return slow ? slowPool : normalPool;
    }

    /** 提交任务（带优先级）。 */
    public <T> Future<T> submit(PriorityThreadPoolExecutor pool, int priority, Callable<T> task) {
        FutureTask<T> future = new FutureTask<>(task);
        pool.execute(future, priority);
        return future;
    }

    /** 池运行状态（大盘/门禁用）。 */
    public Map<String, Object> view() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("normal", view(normalPool));
        out.put("slow", view(slowPool));
        return out;
    }

    private Map<String, Object> view(PriorityThreadPoolExecutor pool) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (pool == null) {
            return m;
        }
        m.put("name", pool.name());
        m.put("concurrency", pool.concurrency());
        m.put("active", pool.activeCount());
        m.put("queue", pool.queueSize());
        m.put("queueCapacity", pool.queueCapacity());
        m.put("completed", pool.completedCount());
        m.put("rejected", pool.rejectedCount());
        return m;
    }

    private void publishGauges() {
        if (normalPool != null) {
            metrics.poolGauge("rag.slo.pool.active", "normal", normalPool::activeCount);
            metrics.poolGauge("rag.slo.pool.queue", "normal", normalPool::queueSize);
        }
        if (slowPool != null) {
            metrics.poolGauge("rag.slo.pool.active", "slow", slowPool::activeCount);
            metrics.poolGauge("rag.slo.pool.queue", "slow", slowPool::queueSize);
        }
    }

    /** 关闭。 */
    @PreDestroy
    public void shutdown() {
        if (normalPool != null) {
            normalPool.shutdown();
        }
        if (slowPool != null) {
            slowPool.shutdown();
        }
    }
}
