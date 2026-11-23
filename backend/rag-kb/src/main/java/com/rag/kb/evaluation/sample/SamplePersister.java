package com.rag.kb.evaluation.sample;

import com.rag.kb.config.EvaluationProperties;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.metric.EvaluationMetrics;
import com.rag.kb.repository.RetrievalSampleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * ============================================================================
 * 样本落库器 SamplePersister（P23 交付物 1 的写端）
 * ----------------------------------------------------------------------------
 * 运行在采样队列的单线程消费者里（异步），职责：
 *   1. 二次确认开关（主链路判定后、写库前可能被 Nacos 关闭）；
 *   2. 单空间上限兜底：countByKbId >= maxSamplesPerKb 则丢弃并 WARN；
 *   3. 落库成功后记录 sampled 指标 + 审计可关联的 traceId 日志。
 * 任何异常都只 WARN（由 SampleQueueDispatcher 再兜一层），绝不影响检索。
 * ============================================================================
 */
@Slf4j
@Component
public class SamplePersister implements SampleQueueDispatcher.SampleWriter {

    /** 样本来源：P23 自动采样（P24 起与 USER_FEEDBACK 区分）。 */
    public static final String SOURCE_AUTO_SAMPLE = "AUTO_SAMPLE";

    private final ObjectProvider<EvaluationProperties> propertiesProvider;

    private final RetrievalSampleRepository sampleRepository;

    private final EvaluationMetrics metrics;

    public SamplePersister(ObjectProvider<EvaluationProperties> propertiesProvider,
                           RetrievalSampleRepository sampleRepository,
                           EvaluationMetrics metrics) {
        this.propertiesProvider = propertiesProvider;
        this.sampleRepository = sampleRepository;
        this.metrics = metrics;
    }

    @Override
    public void write(RetrievalSamplePayload payload) {
        EvaluationProperties props = propertiesProvider == null ? null : propertiesProvider.getIfAvailable();
        if (props == null || !props.isEnabled()) {
            log.debug("[Evaluation] 采样开关已关闭，丢弃排队样本 kb={}", payload.kbId());
            return;
        }
        int cap = props.effectiveMaxSamplesPerKb();
        if (cap > 0) {
            long existing = sampleRepository.countByKbId(payload.kbId());
            if (existing >= cap) {
                log.warn("[Evaluation] 空间样本已达上限（{}），丢弃样本 kb={} exp={}",
                        cap, payload.kbId(), payload.expId());
                return;
            }
        }
        RetrievalSampleEntity entity = new RetrievalSampleEntity();
        entity.setKbId(payload.kbId());
        entity.setExpId(payload.expId());
        entity.setVersion(payload.version());
        entity.setQueryText(payload.query());
        entity.setStrategySig(payload.strategySig());
        entity.setExperimentSig(payload.experimentSig());
        entity.setCacheStatus(payload.cacheStatus());
        entity.setTraceId(payload.traceId());
        entity.setLatencyMs(payload.latencyMs());
        entity.setHitCount(payload.hitCount());
        entity.setRecallJson(payload.recallJson());
        entity.setFusedJson(payload.fusedJson());
        entity.setSource(SOURCE_AUTO_SAMPLE);
        entity.setCreatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(payload.sampledAt()),
                ZoneId.systemDefault()));
        RetrievalSampleEntity saved = sampleRepository.save(entity);
        if (metrics != null) {
            metrics.onSampled(payload.kbId(), payload.expId(), payload.version());
        }
        log.info("[Evaluation] 样本入库 sampleId={} kb={} exp={}/{} cache={} hit={} cost={}ms traceId={}",
                saved.getSampleId(), payload.kbId(), payload.expId(), payload.version(),
                payload.cacheStatus(), payload.hitCount(), payload.latencyMs(), payload.traceId());
    }
}
