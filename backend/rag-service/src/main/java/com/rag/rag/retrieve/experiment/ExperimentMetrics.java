package com.rag.rag.retrieve.experiment;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * ============================================================================
 * 实验指标 ExperimentMetrics（P22 交付物 6，门禁⑥）
 * ----------------------------------------------------------------------------
 * 指标（与 P21 融合指标同一 Micrometer 体系，不新增依赖）：
 *   - counter `kb.retrieval.experiment.group`{expId,version}  请求分组计数（含实验基线组）
 *   - timer   `kb.retrieval.experiment.cost`{expId,version}   单次检索耗时（按实验版本聚合）
 *   - counter `kb.retrieval.experiment.hit`{expId,version}    缓存命中
 *   - counter `kb.retrieval.experiment.miss`{expId,version}   缓存未命中（回源）
 *
 * tag 只有 expId/version 两个，且取值来自配置（有限集合），不会造成基数爆炸。
 * 无 MeterRegistry（单测/裁剪部署）时全部 no-op；任何异常只 warn，不影响检索。
 * 基线请求也会计数（expId=baseline/version=baseline），这样「实验组 vs 基线」可在同一面板对照。
 * ============================================================================
 */
@Slf4j
public class ExperimentMetrics {

    /** 分组计数。 */
    public static final String METRIC_GROUP = "kb.retrieval.experiment.group";

    /** 检索耗时。 */
    public static final String METRIC_COST = "kb.retrieval.experiment.cost";

    /** 缓存命中。 */
    public static final String METRIC_HIT = "kb.retrieval.experiment.hit";

    /** 缓存未命中。 */
    public static final String METRIC_MISS = "kb.retrieval.experiment.miss";

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final boolean enabled;

    /**
     * 构造注入。
     *
     * @param registryProvider 指标注册表（可缺失）
     * @param enabled          `rag.retrieval.experiment.metrics-enabled` 开关
     */
    public ExperimentMetrics(ObjectProvider<MeterRegistry> registryProvider, boolean enabled) {
        this.registryProvider = registryProvider;
        this.enabled = enabled;
    }

    /** 是否启用（状态接口展示）。 */
    public boolean enabled() {
        return enabled;
    }

    /** 记录一次分组路由。 */
    public void onGroup(ExperimentRoute route) {
        if (!enabled || route == null) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return;
            }
            Counter.builder(METRIC_GROUP).tags(tags(route)).register(registry).increment();
        } catch (Exception e) {
            log.warn("[Experiment] 分组指标记录失败（不影响检索） err={}", e.getMessage());
        }
    }

    /** 记录一次检索耗时（毫秒）。 */
    public void onCost(ExperimentRoute route, long millis) {
        if (!enabled || route == null) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return;
            }
            Timer.builder(METRIC_COST).tags(tags(route)).register(registry)
                    .record(Math.max(0L, millis), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warn("[Experiment] 耗时指标记录失败（不影响检索） err={}", e.getMessage());
        }
    }

    /** 记录一次缓存命中。 */
    public void onHit(ExperimentRoute route) {
        bump(METRIC_HIT, route);
    }

    /** 记录一次缓存未命中。 */
    public void onMiss(ExperimentRoute route) {
        bump(METRIC_MISS, route);
    }

    private void bump(String name, ExperimentRoute route) {
        if (!enabled || route == null) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return;
            }
            Counter.builder(name).tags(tags(route)).register(registry).increment();
        } catch (Exception e) {
            log.warn("[Experiment] 指标 {} 记录失败（不影响检索） err={}", name, e.getMessage());
        }
    }

    private static String[] tags(ExperimentRoute route) {
        String expId = route.expId() == null || route.expId().isBlank() ? ExperimentRoute.BASELINE_EXP_ID : route.expId();
        String version = route.version() == null || route.version().isBlank()
                ? ExperimentRoute.BASELINE_VERSION : route.version();
        return new String[]{"expId", expId, "version", version};
    }

    /**
     * 指标快照（无 Prometheus 抓取环境时，可直接从 /api/kb/experiment/list 读到分布）。
     *
     * @return available=true 时含 group / cost / hit / miss / hitRate
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                out.put("available", false);
                return out;
            }
            out.put("available", true);
            out.put("group", counts(registry, METRIC_GROUP));
            out.put("hit", counts(registry, METRIC_HIT));
            out.put("miss", counts(registry, METRIC_MISS));
            List<Map<String, Object>> cost = new ArrayList<>();
            for (Timer t : registry.find(METRIC_COST).timers()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("expId", t.getId().getTag("expId"));
                row.put("version", t.getId().getTag("version"));
                row.put("count", t.count());
                row.put("totalMs", Math.round(t.totalTime(TimeUnit.MILLISECONDS) * 1000.0) / 1000.0);
                row.put("maxMs", Math.round(t.max(TimeUnit.MILLISECONDS) * 1000.0) / 1000.0);
                cost.add(row);
            }
            out.put("cost", cost);
            long hits = sum(registry, METRIC_HIT);
            long misses = sum(registry, METRIC_MISS);
            out.put("hitRate", hits + misses == 0 ? 0.0d
                    : Math.round(hits * 10000.0d / (hits + misses)) / 10000.0d);
        } catch (Exception e) {
            out.put("available", false);
            out.put("error", e.getMessage());
        }
        return out;
    }

    private Map<String, Long> counts(MeterRegistry registry, String name) {
        Map<String, Long> map = new TreeMap<>();
        for (Counter c : registry.find(name).counters()) {
            String key = c.getId().getTag("expId") + "/" + c.getId().getTag("version");
            map.merge(key, (long) c.count(), Long::sum);
        }
        return map;
    }

    private long sum(MeterRegistry registry, String name) {
        long total = 0L;
        for (Counter c : registry.find(name).counters()) {
            total += (long) c.count();
        }
        return total;
    }
}
