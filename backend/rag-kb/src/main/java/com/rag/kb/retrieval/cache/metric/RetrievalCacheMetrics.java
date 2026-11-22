package com.rag.kb.retrieval.cache.metric;

import com.rag.kb.config.RetrievalCacheProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 检索缓存指标 RetrievalCacheMetrics（P20 门禁⑤）
 * ----------------------------------------------------------------------------
 * 双轨观测：
 *   1. Micrometer（MeterRegistry 存在时）：暴露给 /actuator/prometheus，便于接 Grafana；
 *   2. 进程内 AtomicLong：管理接口 /api/kb/retrieval-cache/status 直接返回，
 *      不依赖 actuator 且便于门禁脚本断言（命中率实时计算）。
 *
 * 指标口径（与门禁⑤一致）：
 *   hit{l1} / hit{l2} / miss / skipped(不缓存：黑名单/超大结果/重排关闭等) /
 *   invalidated / preheat{success|failure}
 * ============================================================================
 */
@Slf4j
public class RetrievalCacheMetrics {

    private final RetrievalCacheProperties properties;

    private final MeterRegistry registry;

    private final AtomicLong l1Hits = new AtomicLong();
    private final AtomicLong l2Hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();
    private final AtomicLong invalidated = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong preheatSuccess = new AtomicLong();
    private final AtomicLong preheatFailure = new AtomicLong();

    private Counter l1HitCounter;
    private Counter l2HitCounter;
    private Counter missCounter;
    private Counter skipCounter;
    private Counter invalidateCounter;
    private Counter writeCounter;
    private Counter preheatOkCounter;
    private Counter preheatFailCounter;

    /**
     * 构造注入。
     *
     * @param properties 缓存配置（metricsEnabled 热开关）
     * @param registry   Micrometer 注册表（可缺省）
     */
    public RetrievalCacheMetrics(RetrievalCacheProperties properties, ObjectProvider<MeterRegistry> registry) {
        this.properties = properties;
        this.registry = registry.getIfAvailable();
        if (this.registry != null) {
            this.l1HitCounter = Counter.builder("kb.retrieval.cache.hits").tag("layer", "l1")
                    .description("检索缓存 L1 命中次数").register(this.registry);
            this.l2HitCounter = Counter.builder("kb.retrieval.cache.hits").tag("layer", "l2")
                    .description("检索缓存 L2 命中次数").register(this.registry);
            this.missCounter = Counter.builder("kb.retrieval.cache.misses")
                    .description("检索缓存未命中次数").register(this.registry);
            this.skipCounter = Counter.builder("kb.retrieval.cache.skipped")
                    .description("检索缓存跳过次数（黑名单/超大结果/不缓存重排）").register(this.registry);
            this.invalidateCounter = Counter.builder("kb.retrieval.cache.invalidations")
                    .description("检索缓存失效次数").register(this.registry);
            this.writeCounter = Counter.builder("kb.retrieval.cache.writes")
                    .description("检索缓存写入次数").register(this.registry);
            this.preheatOkCounter = Counter.builder("kb.retrieval.cache.preheat").tag("result", "success")
                    .description("检索缓存预热成功次数").register(this.registry);
            this.preheatFailCounter = Counter.builder("kb.retrieval.cache.preheat").tag("result", "failure")
                    .description("检索缓存预热失败次数").register(this.registry);
            log.info("[RetrievalCache] Micrometer 指标已注册（kb.retrieval.cache.*）");
        } else {
            log.info("[RetrievalCache] 无 MeterRegistry，指标仅在本进程内统计");
        }
    }

    /** L1 命中。 */
    public void onL1Hit() {
        l1Hits.incrementAndGet();
        count(l1HitCounter);
    }

    /** L2 命中。 */
    public void onL2Hit() {
        l2Hits.incrementAndGet();
        count(l2HitCounter);
    }

    /** 未命中。 */
    public void onMiss() {
        misses.incrementAndGet();
        count(missCounter);
    }

    /** 跳过缓存（不计入未命中，命中率分母不含跳过）。 */
    public void onSkip() {
        skipped.incrementAndGet();
        count(skipCounter);
    }

    /**
     * 失效。
     *
     * @param keys 失效 key 数（0 也计一次事件，便于观测触发频率）
     */
    public void onInvalidate(int keys) {
        invalidated.incrementAndGet();
        count(invalidateCounter);
    }

    /** 写入。 */
    public void onWrite() {
        writes.incrementAndGet();
        count(writeCounter);
    }

    /** 预热成功。 */
    public void onPreheatSuccess() {
        preheatSuccess.incrementAndGet();
        count(preheatOkCounter);
    }

    /** 预热失败。 */
    public void onPreheatFailure() {
        preheatFailure.incrementAndGet();
        count(preheatFailCounter);
    }

    /** 命中率（hit/(hit+miss)，无请求时 0）。 */
    public double hitRate() {
        long hit = l1Hits.get() + l2Hits.get();
        long total = hit + misses.get();
        return total == 0 ? 0.0 : Math.round(hit * 10000.0 / total) / 10000.0;
    }

    /** L1 命中数。 */
    public long l1Hits() {
        return l1Hits.get();
    }

    /** L2 命中数。 */
    public long l2Hits() {
        return l2Hits.get();
    }

    /** 未命中数。 */
    public long misses() {
        return misses.get();
    }

    /** 跳过数。 */
    public long skipped() {
        return skipped.get();
    }

    /** 失效事件数。 */
    public long invalidated() {
        return invalidated.get();
    }

    /** 写入数。 */
    public long writes() {
        return writes.get();
    }

    /** 预热成功数。 */
    public long preheatSuccess() {
        return preheatSuccess.get();
    }

    /** 预热失败数。 */
    public long preheatFailure() {
        return preheatFailure.get();
    }

    /** 指标开关关闭时不打点（热开关，无需重启）。 */
    private void count(Counter counter) {
        if (counter != null && properties.isMetricsEnabled()) {
            counter.increment();
        }
    }
}
