package com.rag.kb.diagnose.metric;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * ============================================================================
 * 诊断指标 DiagnoseMetrics（P25 交付物 6）
 * ----------------------------------------------------------------------------
 *   counter rag_alarm_trigger_total{root_cause=...}   规则触发计数（按根因）
 *   timer   rag_diagnose_run_duration                 诊断轮次耗时
 *   counter rag_alarm_tickets_total                   新工单数
 *   counter rag_alarm_merged_total                    合并/去噪命中数
 *   counter rag_alarm_dropped_total                   达到工单上限被丢弃（只落审计）
 *   counter rag_alarm_suppressed_total                静默/抑制拦截数
 *   counter rag_alarm_push_failed_total               推送失败数
 *
 * 无 MeterRegistry（单测/裁剪部署）时全部 no-op；异常只 WARN，不影响诊断与问答。
 * ============================================================================
 */
@Slf4j
public class DiagnoseMetrics {

    /** 规则触发（tag root_cause）。 */
    public static final String METRIC_TRIGGER = "rag_alarm_trigger_total";

    /** 诊断耗时。 */
    public static final String METRIC_RUN_DURATION = "rag_diagnose_run_duration";

    /** 新工单。 */
    public static final String METRIC_TICKETS = "rag_alarm_tickets_total";

    /** 合并去噪。 */
    public static final String METRIC_MERGED = "rag_alarm_merged_total";

    /** 上限丢弃。 */
    public static final String METRIC_DROPPED = "rag_alarm_dropped_total";

    /** 静默拦截。 */
    public static final String METRIC_SUPPRESSED = "rag_alarm_suppressed_total";

    /** 推送失败。 */
    public static final String METRIC_PUSH_FAILED = "rag_alarm_push_failed_total";

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final boolean enabled;

    public DiagnoseMetrics(ObjectProvider<MeterRegistry> registryProvider, boolean enabled) {
        this.registryProvider = registryProvider;
        this.enabled = enabled;
    }

    /** 是否启用。 */
    public boolean enabled() {
        return enabled;
    }

    /** 规则触发（根因维度）。 */
    public void onTrigger(String rootCause) {
        count(METRIC_TRIGGER, "root_cause", rootCause == null ? "UNKNOWN" : rootCause);
    }

    /** 新工单。 */
    public void onTicketCreated() {
        count(METRIC_TICKETS);
    }

    /** 合并去噪。 */
    public void onMerged() {
        count(METRIC_MERGED);
    }

    /** 工单上限丢弃。 */
    public void onDropped() {
        count(METRIC_DROPPED);
    }

    /** 静默拦截。 */
    public void onSuppressed() {
        count(METRIC_SUPPRESSED);
    }

    /** 推送失败。 */
    public void onPushFailed() {
        count(METRIC_PUSH_FAILED);
    }

    /** 诊断轮次耗时。 */
    public void recordRun(long millis) {
        if (!enabled) {
            return;
        }
        try {
            MeterRegistry registry = registry();
            if (registry != null) {
                Timer.builder(METRIC_RUN_DURATION).register(registry).record(millis, TimeUnit.MILLISECONDS);
            }
        } catch (Exception e) {
            log.warn("[Diagnose] 诊断耗时指标失败 err={}", e.getMessage());
        }
    }

    private void count(String name, String... tags) {
        if (!enabled) {
            return;
        }
        try {
            MeterRegistry registry = registry();
            if (registry == null) {
                return;
            }
            Counter.builder(name).tags(tags).register(registry).increment();
        } catch (Exception e) {
            log.warn("[Diagnose] 指标记录失败 name={} err={}", name, e.getMessage());
        }
    }

    private MeterRegistry registry() {
        return registryProvider == null ? null : registryProvider.getIfAvailable();
    }

    /** 指标快照（状态接口）。 */
    public Map<String, Double> snapshot() {
        Map<String, Double> map = new LinkedHashMap<>();
        try {
            MeterRegistry registry = registry();
            if (registry == null) {
                return map;
            }
            registry.getMeters().forEach(m -> {
                String name = m.getId().getName();
                if (name.startsWith("rag_alarm") || name.startsWith("rag_diagnose")) {
                    // 带 tag 的计量（如 rag_alarm_trigger_total{root_cause=LOW_RECALL}）按 tag 维度分键，
                    // 避免同名不同 tag 互相覆盖导致状态接口只看到最后一个值。
                    StringBuilder key = new StringBuilder(name);
                    m.getId().getTags().forEach(t -> key.append('{').append(t.getKey()).append('=')
                            .append(t.getValue()).append('}'));
                    map.put(key.toString(), m.measure().iterator().hasNext()
                            ? m.measure().iterator().next().getValue() : 0.0);
                }
            });
        } catch (Exception e) {
            log.warn("[Diagnose] 指标快照失败 err={}", e.getMessage());
        }
        return map;
    }
}
