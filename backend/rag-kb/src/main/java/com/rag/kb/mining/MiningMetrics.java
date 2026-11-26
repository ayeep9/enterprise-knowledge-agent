package com.rag.kb.mining;

import com.rag.common.tenant.TenantContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 挖掘指标 MiningMetrics（P29 交付物 8）。
 * <p>
 *   rag_mining_mined_total{hard_case_type,kbId}
 *   rag_dataset_export_total{format,kbId}
 *   rag_reindex_trigger_total{kbId,reason}
 *   rag_mining_duration_seconds / rag_dataset_export_duration_seconds / rag_reindex_duration_seconds
 * </p>
 * 无 MeterRegistry 时 no-op；异常只 warn，绝不影响离线任务。
 */
@Slf4j
public class MiningMetrics {

    public static final String MINED = "rag_mining_mined_total";
    public static final String EXPORT = "rag_dataset_export_total";
    public static final String REINDEX_TRIGGER = "rag_reindex_trigger_total";
    public static final String MINING_DURATION = "rag_mining_duration_seconds";
    public static final String EXPORT_DURATION = "rag_dataset_export_duration_seconds";
    public static final String REINDEX_DURATION = "rag_reindex_duration_seconds";

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final boolean enabled;

    public MiningMetrics(ObjectProvider<MeterRegistry> registryProvider, boolean enabled) {
        this.registryProvider = registryProvider;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    /** 难例计数（同一样本多标签各计一次）。 */
    public void onMined(String type, String kbId, int count) {
        count(MINED, count, "hard_case_type", type, "kbId", kbId);
    }

    /** 导出计数。 */
    public void onExport(String format, String kbId, int rows) {
        count(EXPORT, rows, "format", format, "kbId", kbId);
    }

    /** 重索引触发计数。 */
    public void onReindexTrigger(String kbId, String reason) {
        count(REINDEX_TRIGGER, 1, "kbId", kbId, "reason", reason);
    }

    /** 挖掘耗时。 */
    public void onMiningDuration(long millis) {
        timer(MINING_DURATION, millis);
    }

    /** 导出耗时。 */
    public void onExportDuration(long millis) {
        timer(EXPORT_DURATION, millis);
    }

    /** 重索引耗时。 */
    public void onReindexDuration(long millis) {
        timer(REINDEX_DURATION, millis);
    }

    private void count(String name, int amount, String... tags) {
        if (!enabled || amount <= 0) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return;
            }
            // P30：P29 挖掘/导出/重索引指标自动追加 tenant 标签。
            Counter.builder(name).tags(Tags.of(tags).and("tenant", TenantContext.currentTenant()))
                    .register(registry).increment(amount);
        } catch (Exception e) {
            log.warn("[Mining] 指标记录失败 name={} err={}", name, e.getMessage());
        }
    }

    private void timer(String name, long millis) {
        if (!enabled) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry != null) {
                Timer.builder(name).tags("tenant", TenantContext.currentTenant())
                        .register(registry).record(millis, TimeUnit.MILLISECONDS);
            }
        } catch (Exception e) {
            log.warn("[Mining] 耗时指标失败 name={} err={}", name, e.getMessage());
        }
    }

    /** 指标快照（status/报表）。 */
    public Map<String, Double> snapshot() {
        Map<String, Double> map = new LinkedHashMap<>();
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return map;
            }
            registry.getMeters().forEach(m -> {
                if (m.getId().getName().startsWith("rag_mining_") || m.getId().getName().startsWith("rag_dataset_")
                        || m.getId().getName().startsWith("rag_reindex_")) {
                    map.put(m.getId().getName(), m.measure().iterator().hasNext()
                            ? m.measure().iterator().next().getValue() : 0.0);
                }
            });
        } catch (Exception e) {
            log.warn("[Mining] 指标快照失败 err={}", e.getMessage());
        }
        return map;
    }
}
