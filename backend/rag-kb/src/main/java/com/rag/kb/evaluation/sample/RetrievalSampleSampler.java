package com.rag.kb.evaluation.sample;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.EvaluationProperties;
import com.rag.kb.metric.EvaluationMetrics;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.experiment.ExperimentContext;
import com.rag.rag.retrieve.experiment.ExperimentRoute;
import com.rag.rag.retrieve.strategy.FusionSignatureProvider;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 检索采样器 RetrievalSampleSampler（P23 交付物 1 核心 / 门禁①②⑤）
 * ----------------------------------------------------------------------------
 * 在线程内只做「廉价判定」：开关 → 比例 → 单空间 → 去重 → 入队，绝不查库写库；
 * 构建 JSON 与 DB 写入分别在入队前（小对象序列化）与异步线程（SamplePersister）。
 *
 * 归属空间：可见集必须恰好属于单一 kbId 才采样（与 P22 实验路由一致），
 *          多空间/空集直接跳过，避免「样本归属不明」污染报表。
 * 实验标签：取自 P22 ExperimentContext（expId/version/experimentSig），基线记 baseline。
 * 策略签名：取自 P21 FusionSignatureProvider，用于离线复现融合参数。
 * 缓存状态：取自 RetrievalCacheDecorator 写入的 CacheAccessSignal。
 * ============================================================================
 */
@Slf4j
@Component
public class RetrievalSampleSampler {

    private final ObjectProvider<EvaluationProperties> propertiesProvider;

    private final SampleQueueDispatcher dispatcher;

    private final SamplePayloadBuilder payloadBuilder;

    private final SampleDeduper deduper;

    private final EvaluationMetrics metrics;

    private final ObjectProvider<DocumentRepository> documentRepository;

    private final ObjectProvider<FusionSignatureProvider> fusionSignatureProvider;

    private final AtomicLong sequence = new AtomicLong();

    public RetrievalSampleSampler(ObjectProvider<EvaluationProperties> propertiesProvider,
                                 SampleQueueDispatcher dispatcher,
                                 SamplePayloadBuilder payloadBuilder,
                                 SampleDeduper deduper,
                                 EvaluationMetrics metrics,
                                 ObjectProvider<DocumentRepository> documentRepository,
                                 ObjectProvider<FusionSignatureProvider> fusionSignatureProvider) {
        this.propertiesProvider = propertiesProvider;
        this.dispatcher = dispatcher;
        this.payloadBuilder = payloadBuilder;
        this.deduper = deduper;
        this.metrics = metrics;
        this.documentRepository = documentRepository;
        this.fusionSignatureProvider = fusionSignatureProvider;
    }

    /**
     * 判定并提交一条样本（任何异常都吞掉，绝不影响检索）。
     *
     * @param query         问句
     * @param visibleDocIds 可见文档集
     * @param chunks        检索结果
     * @param latencyMs     耗时
     * @param cacheStatus   缓存状态（HIT_L1/HIT_L2/MISS/BYPASS）
     */
    public void maybeSample(String query, Collection<Long> visibleDocIds, List<HybridChunk> chunks,
                            long latencyMs, String cacheStatus) {
        try {
            EvaluationProperties props = propertiesProvider == null ? null : propertiesProvider.getIfAvailable();
            if (props == null || !props.isEnabled()) {
                return;
            }
            double rate = props.effectiveSampleRate();
            if (rate <= 0 || chunks == null || chunks.isEmpty() || query == null || query.isBlank()) {
                return;
            }
            if (Math.random() >= rate) {
                return;
            }
            String kbId = singleKbId(visibleDocIds);
            if (kbId == null) {
                return;
            }
            ExperimentRoute route = ExperimentContext.current();
            String expId = route == null ? ExperimentRoute.BASELINE_EXP_ID : route.expId();
            String version = route == null ? ExperimentRoute.BASELINE_VERSION : route.version();
            String experimentSig = route == null ? null : route.experimentSignature();
            String dedupKey = kbId + "|" + normalize(query) + "|" + expId + "|" + version;
            if (!deduper.accept(dedupKey, System.currentTimeMillis(), props.dedupWindowMs())) {
                if (metrics != null) {
                    metrics.onDedup();
                }
                return;
            }
            String strategySig = strategySignature();
            String traceId = traceId();
            RetrievalSamplePayload payload = payloadBuilder.build(kbId, expId, version, query,
                    strategySig, experimentSig, cacheStatus, traceId,
                    (int) Math.max(0, latencyMs), chunks, props.effectiveTopChunks());
            boolean accepted = dispatcher.submit(payload);
            if (!accepted && metrics != null) {
                metrics.onQueueDropped();
            }
            if (accepted) {
                log.debug("[Evaluation] 样本已入队 kb={} exp={}/{} cache={} cost={}ms traceId={}",
                        kbId, expId, version, cacheStatus, latencyMs, traceId);
            }
        } catch (Exception e) {
            log.warn("[Evaluation] 采样判定异常（忽略，不影响检索） err={}", e.getMessage());
        }
    }

    /** 可见集是否恰好属于单一空间。 */
    private String singleKbId(Collection<Long> visibleDocIds) {
        if (visibleDocIds == null || visibleDocIds.isEmpty()) {
            return null;
        }
        try {
            DocumentRepository repo = documentRepository == null ? null : documentRepository.getIfAvailable();
            if (repo == null) {
                return null;
            }
            List<String> kbIds = repo.findDistinctKbIdsByDocIdIn(visibleDocIds);
            if (kbIds == null) {
                return null;
            }
            String only = null;
            for (String kb : kbIds) {
                if (kb == null || kb.isBlank()) {
                    continue;
                }
                if (only == null) {
                    only = kb;
                } else if (!only.equals(kb)) {
                    return null;
                }
            }
            return only;
        } catch (Exception e) {
            log.debug("[Evaluation] 空间推导失败，跳过采样 err={}", e.getMessage());
            return null;
        }
    }

    private String strategySignature() {
        try {
            FusionSignatureProvider provider = fusionSignatureProvider == null
                    ? null : fusionSignatureProvider.getIfAvailable();
            return provider == null ? null : provider.strategySignature();
        } catch (Exception e) {
            return null;
        }
    }

    private String traceId() {
        try {
            String mdc = MDC.get("traceId");
            if (mdc != null && !mdc.isBlank()) {
                return mdc;
            }
        } catch (Exception ignored) {
            // MDC 在部分线程不可用，忽略
        }
        return "eval-" + System.currentTimeMillis() + "-" + sequence.incrementAndGet()
                + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String normalize(String query) {
        return query.trim().toLowerCase();
    }

    /** 队列深度（状态接口）。 */
    public int queueDepth() {
        return dispatcher.depth();
    }
}
