package com.rag.rag.retrieve.strategy;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * ============================================================================
 * 融合策略埋点 FusionMetrics（P21，门禁④）
 * ----------------------------------------------------------------------------
 * 指标（复用 P20 的 Micrometer 体系，不新增依赖）：
 *   - counter    `kb.retrieval.fusion.strategy.used`{strategy, degraded}  策略使用计数
 *   - timer      `kb.retrieval.fusion.cost`{strategy}                     单次融合耗时
 *   - summary    `kb.retrieval.fusion.score.vector`                       向量原始分分布
 *   - summary    `kb.retrieval.fusion.score.bm25`                         BM25 原始分分布
 * 无 MeterRegistry（单测/裁剪部署）时全部 no-op；任何异常只 warn，不影响检索。
 * ============================================================================
 */
@Slf4j
public class FusionMetrics {

    /** 策略使用计数。 */
    public static final String METRIC_USED = "kb.retrieval.fusion.strategy.used";

    /** 融合耗时。 */
    public static final String METRIC_COST = "kb.retrieval.fusion.cost";

    /** 向量原始分分布。 */
    public static final String METRIC_SCORE_VECTOR = "kb.retrieval.fusion.score.vector";

    /** BM25 原始分分布。 */
    public static final String METRIC_SCORE_BM25 = "kb.retrieval.fusion.score.bm25";

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final boolean enabled;

    /**
     * 构造注入。
     *
     * @param registryProvider 指标注册表（可缺失）
     * @param enabled          `rag.retrieval.fusion.metrics-enabled` 开关
     */
    public FusionMetrics(ObjectProvider<MeterRegistry> registryProvider, boolean enabled) {
        this.registryProvider = registryProvider;
        this.enabled = enabled;
    }

    /**
     * 记录一次融合。
     *
     * @param strategy 实际生效策略名（不含降级标记，避免 tag 基数膨胀）
     * @param degraded 是否降级
     * @param nanos    耗时（纳秒）
     * @param chunks   融合结果（取原始分做分布）
     */
    public void onFusion(String strategy, boolean degraded, long nanos, List<FusedChunk> chunks) {
        if (!enabled) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return;
            }
            registry.counter(METRIC_USED, "strategy", strategy, "degraded", String.valueOf(degraded)).increment();
            Timer.builder(METRIC_COST).tag("strategy", strategy).register(registry)
                    .record(nanos, TimeUnit.NANOSECONDS);
            if (chunks != null && !chunks.isEmpty()) {
                DistributionSummary v = DistributionSummary.builder(METRIC_SCORE_VECTOR).register(registry);
                DistributionSummary b = DistributionSummary.builder(METRIC_SCORE_BM25).register(registry);
                for (FusedChunk c : chunks) {
                    v.record(c.vectorScore());
                    b.record(c.bm25Score());
                }
            }
        } catch (Exception e) {
            log.warn("[FusionStrategy] 指标记录失败（不影响检索） err={}", e.getMessage());
        }
    }

    /** 是否启用（状态接口展示）。 */
    public boolean enabled() {
        return enabled;
    }

    /**
     * 指标快照（门禁④：无 Prometheus 抓取环境时，可在 `/api/kb/fusion-strategy/current` 直接读到分布）。
     *
     * @return available=true 时含 strategyUsed / strategyDegraded / cost / scoreVector / scoreBm25
     */
    public java.util.Map<String, Object> snapshot() {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                out.put("available", false);
                return out;
            }
            out.put("available", true);
            java.util.Map<String, Long> used = new java.util.TreeMap<>();
            java.util.Map<String, Long> degradedCount = new java.util.TreeMap<>();
            for (io.micrometer.core.instrument.Counter c : registry.find(METRIC_USED).counters()) {
                String s = c.getId().getTag("strategy");
                boolean d = Boolean.parseBoolean(c.getId().getTag("degraded"));
                java.util.Map<String, Long> target = d ? degradedCount : used;
                target.merge(s == null ? "unknown" : s, (long) c.count(), Long::sum);
            }
            out.put("strategyUsed", used);
            out.put("strategyDegraded", degradedCount);
            java.util.List<java.util.Map<String, Object>> cost = new java.util.ArrayList<>();
            for (Timer t : registry.find(METRIC_COST).timers()) {
                java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("strategy", t.getId().getTag("strategy"));
                row.put("count", t.count());
                row.put("totalMs", Math.round(t.totalTime(TimeUnit.MILLISECONDS) * 1000.0) / 1000.0);
                row.put("maxMs", Math.round(t.max(TimeUnit.MILLISECONDS) * 1000.0) / 1000.0);
                cost.add(row);
            }
            out.put("cost", cost);
            out.put("scoreVector", summary(registry, METRIC_SCORE_VECTOR));
            out.put("scoreBm25", summary(registry, METRIC_SCORE_BM25));
        } catch (Exception e) {
            out.put("available", false);
            out.put("error", e.getMessage());
        }
        return out;
    }

    private java.util.Map<String, Object> summary(MeterRegistry registry, String name) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        DistributionSummary s = registry.find(name).summary();
        if (s == null) {
            m.put("count", 0L);
            return m;
        }
        m.put("count", s.count());
        m.put("mean", Math.round(s.mean() * 10000.0) / 10000.0);
        m.put("max", s.max());
        return m;
    }
}
