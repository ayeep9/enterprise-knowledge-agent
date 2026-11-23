package com.rag.kb.feedback;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 反馈指标 FeedbackMetrics（P24，交付物 6）
 * ----------------------------------------------------------------------------
 *   counter kb.retrieval.feedback.submit{kbId,expId,feedbackType} 反馈提交
 *   counter kb.retrieval.feedback.reflow                            成功回流样本
 *   counter kb.retrieval.feedback.dedupe.drop                       去重丢弃
 *   counter kb.retrieval.feedback.retry                             落库重试
 *
 * 无 MeterRegistry（单测/裁剪部署）时全部 no-op；异常只 warn，不影响提交。
 * ============================================================================
 */
@Slf4j
public class FeedbackMetrics {

    /** 提交计数。 */
    public static final String METRIC_SUBMIT = "kb.retrieval.feedback.submit";
    /** 回流计数。 */
    public static final String METRIC_REFLOW = "kb.retrieval.feedback.reflow";
    /** 去重丢弃。 */
    public static final String METRIC_DEDUPE_DROP = "kb.retrieval.feedback.dedupe.drop";
    /** 重试计数。 */
    public static final String METRIC_RETRY = "kb.retrieval.feedback.retry";

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final boolean enabled;

    /**
     * 构造。
     *
     * @param registryProvider 注册表（可空）
     * @param enabled          指标开关
     */
    public FeedbackMetrics(ObjectProvider<MeterRegistry> registryProvider, boolean enabled) {
        this.registryProvider = registryProvider;
        this.enabled = enabled;
    }

    /** 是否启用。 */
    public boolean enabled() {
        return enabled;
    }

    /** 反馈提交。 */
    public void onSubmit(String feedbackType, String kbId, String expId) {
        count(METRIC_SUBMIT, "feedbackType", feedbackType == null ? "UNKNOWN" : feedbackType,
                "kbId", kbId, "expId", expId);
    }

    /** 回流成功。 */
    public void onReflow() {
        count(METRIC_REFLOW);
    }

    /** 去重丢弃。 */
    public void onDedupeDrop() {
        count(METRIC_DEDUPE_DROP);
    }

    /** 落库重试。 */
    public void onRetry() {
        count(METRIC_RETRY);
    }

    private void count(String name, String... tags) {
        if (!enabled) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return;
            }
            Counter.builder(name).tags(tags).register(registry).increment();
        } catch (Exception e) {
            log.warn("[Feedback] 指标记录失败 name={} err={}", name, e.getMessage());
        }
    }

    /** 计数器快照（状态接口）。 */
    public Map<String, Double> snapshot() {
        Map<String, Double> map = new LinkedHashMap<>();
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry == null) {
                return map;
            }
            registry.getMeters().forEach(m -> {
                String name = m.getId().getName();
                if (name.startsWith("kb.retrieval.feedback.")) {
                    map.put(name, m.measure().iterator().hasNext()
                            ? m.measure().iterator().next().getValue() : 0.0);
                }
            });
        } catch (Exception e) {
            log.warn("[Feedback] 指标快照失败 err={}", e.getMessage());
        }
        return map;
    }
}
