package com.rag.kb.metric;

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
 * 评估指标 EvaluationMetrics（P23 交付物 6 / 门禁⑥）
 * ----------------------------------------------------------------------------
 *   counter kb.retrieval.evaluation.sampled{kbId,expId,version}   采样入库计数
 *   counter kb.retrieval.evaluation.annotation.score{dimension,score} 三维打分分布
 *   counter kb.retrieval.evaluation.bad_sample{badType}           坏样本标记
 *   timer   kb.retrieval.evaluation.queue.delay                   采样队列延迟
 *   counter kb.retrieval.evaluation.queue.drop / write_failed     降级计数
 *
 * 无 MeterRegistry（单测/裁剪部署）时全部 no-op；异常只 warn，不影响检索。
 * ============================================================================
 */
@Slf4j
public class EvaluationMetrics {

    /** 采样计数。 */
    public static final String METRIC_SAMPLED = "kb.retrieval.evaluation.sampled";

    /** 打分分布。 */
    public static final String METRIC_SCORE = "kb.retrieval.evaluation.annotation.score";

    /** 坏样本。 */
    public static final String METRIC_BAD_SAMPLE = "kb.retrieval.evaluation.bad_sample";

    /** 队列延迟。 */
    public static final String METRIC_QUEUE_DELAY = "kb.retrieval.evaluation.queue.delay";

    /** 队列丢弃。 */
    public static final String METRIC_QUEUE_DROP = "kb.retrieval.evaluation.queue.drop";

    /** 落库失败。 */
    public static final String METRIC_WRITE_FAILED = "kb.retrieval.evaluation.write.failed";

    /** 去重跳过。 */
    public static final String METRIC_DEDUP = "kb.retrieval.evaluation.dedup";

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final boolean enabled;

    public EvaluationMetrics(ObjectProvider<MeterRegistry> registryProvider, boolean enabled) {
        this.registryProvider = registryProvider;
        this.enabled = enabled;
    }

    /** 是否启用。 */
    public boolean enabled() {
        return enabled;
    }

    /** 采样计数。 */
    public void onSampled(String kbId, String expId, String version) {
        count(METRIC_SAMPLED, "kbId", kbId, "expId", expId, "version", version);
    }

    /** 三维打分。 */
    public void onScore(String dimension, int score) {
        count(METRIC_SCORE, "dimension", dimension, "score", String.valueOf(score));
    }

    /** 坏样本标记。 */
    public void onBadSample(String badType) {
        count(METRIC_BAD_SAMPLE, "badType", badType == null ? "UNKNOWN" : badType);
    }

    /** 队列延迟。 */
    public void onQueueDelay(long millis) {
        if (!enabled) {
            return;
        }
        try {
            MeterRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry != null) {
                Timer.builder(METRIC_QUEUE_DELAY).register(registry).record(millis, TimeUnit.MILLISECONDS);
            }
        } catch (Exception e) {
            log.warn("[Evaluation] 队列延迟指标失败 err={}", e.getMessage());
        }
    }

    /** 队列丢弃。 */
    public void onQueueDropped() {
        count(METRIC_QUEUE_DROP);
    }

    /** 落库失败。 */
    public void onWriteFailed() {
        count(METRIC_WRITE_FAILED);
    }

    /** 去重跳过。 */
    public void onDedup() {
        count(METRIC_DEDUP);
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
            log.warn("[Evaluation] 指标记录失败 name={} err={}", name, e.getMessage());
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
                if (name.startsWith("kb.retrieval.evaluation.")) {
                    map.put(name, m.measure().iterator().hasNext()
                            ? m.measure().iterator().next().getValue() : 0.0);
                }
            });
        } catch (Exception e) {
            log.warn("[Evaluation] 指标快照失败 err={}", e.getMessage());
        }
        return map;
    }
}
