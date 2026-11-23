package com.rag.kb.evaluation.sample;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.EvaluationProperties;
import com.rag.kb.metric.EvaluationMetrics;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.experiment.ExperimentRoute;
import com.rag.rag.retrieve.strategy.FusionSignatureProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 采样判定单测（P23 门禁①②⑥：开关/比例/多空间跳过/去重/队列拒绝）。
 */
class RetrievalSampleSamplerTest {

    private EvaluationProperties props;

    private SampleQueueDispatcher dispatcher;

    private EvaluationMetrics metrics;

    private DocumentRepository documentRepository;

    private FusionSignatureProvider signatureProvider;

    private RetrievalSampleSampler sampler;

    private final List<HybridChunk> chunks = List.of(
            new HybridChunk(157L, 0, "员工手册", "请假需提前一天", 0.72, 1.2, 1.92, "both"));

    @BeforeEach
    void setUp() {
        props = new EvaluationProperties();
        props.setEnabled(true);
        props.setSampleRate(1.0);
        dispatcher = mock(SampleQueueDispatcher.class);
        when(dispatcher.submit(any())).thenReturn(true);
        metrics = mock(EvaluationMetrics.class);
        documentRepository = mock(DocumentRepository.class);
        when(documentRepository.findDistinctKbIdsByDocIdIn(anyCollection())).thenReturn(List.of("kb-a"));
        signatureProvider = mock(FusionSignatureProvider.class);
        when(signatureProvider.strategySignature()).thenReturn("sig-1");

        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("evaluationProperties", props);
        factory.registerSingleton("documentRepository", documentRepository);
        factory.registerSingleton("fusionSignatureProvider", signatureProvider);
        sampler = new RetrievalSampleSampler(
                factory.getBeanProvider(EvaluationProperties.class),
                dispatcher,
                new SamplePayloadBuilder(new ObjectMapper()),
                new SampleDeduper(),
                metrics,
                factory.getBeanProvider(DocumentRepository.class),
                factory.getBeanProvider(FusionSignatureProvider.class));
    }

    @Test
    void disabledSwitchSkipsEverything() {
        props.setEnabled(false);
        sampler.maybeSample("请假的流程是什么？", List.of(157L), chunks, 10, "MISS");
        verify(dispatcher, never()).submit(any());
    }

    @Test
    void zeroRateSkipsEverything() {
        props.setSampleRate(0.0);
        sampler.maybeSample("请假的流程是什么？", List.of(157L), chunks, 10, "MISS");
        verify(dispatcher, never()).submit(any());
    }

    @Test
    void multiSpaceVisibleSetIsSkipped() {
        when(documentRepository.findDistinctKbIdsByDocIdIn(anyCollection()))
                .thenReturn(List.of("kb-a", "kb-b"));
        sampler.maybeSample("请假的流程是什么？", List.of(157L, 174L), chunks, 10, "MISS");
        verify(dispatcher, never()).submit(any());
    }

    @Test
    void emptyChunksOrQueryAreSkipped() {
        sampler.maybeSample("q", List.of(157L), List.of(), 10, "MISS");
        sampler.maybeSample(" ", List.of(157L), chunks, 10, "MISS");
        verify(dispatcher, never()).submit(any());
    }

    @Test
    void repositoryFailureIsSwallowed() {
        when(documentRepository.findDistinctKbIdsByDocIdIn(anyCollection()))
                .thenThrow(new RuntimeException("db down"));
        sampler.maybeSample("请假的流程是什么？", List.of(157L), chunks, 10, "MISS");
        verify(dispatcher, never()).submit(any());
    }

    @Test
    void submitsBaselinePayloadWithSignaturesAndCacheStatus() {
        sampler.maybeSample("请假的流程是什么？", List.of(157L), chunks, 33, "HIT_L1");

        ArgumentCaptor<RetrievalSamplePayload> captor = ArgumentCaptor.forClass(RetrievalSamplePayload.class);
        verify(dispatcher).submit(captor.capture());
        RetrievalSamplePayload payload = captor.getValue();
        assertEquals("kb-a", payload.kbId());
        assertEquals(ExperimentRoute.BASELINE_EXP_ID, payload.expId());
        assertEquals(ExperimentRoute.BASELINE_VERSION, payload.version());
        assertNull(payload.experimentSig());
        assertEquals("sig-1", payload.strategySig());
        assertEquals("HIT_L1", payload.cacheStatus());
        assertEquals(33, payload.latencyMs());
        assertEquals(1, payload.hitCount());
        assertTrue(payload.traceId().startsWith("eval-"));
        assertTrue(payload.recallJson().contains("157"));
    }

    @Test
    void duplicateQueryWithinWindowIsDroppedByDeduper() {
        sampler.maybeSample("请假的流程是什么？", List.of(157L), chunks, 10, "MISS");
        sampler.maybeSample("请假的流程是什么？", List.of(157L), chunks, 12, "L1");
        verify(dispatcher, times(1)).submit(any());
        verify(metrics).onDedup();
    }

    @Test
    void queueRejectionIsCounted() {
        when(dispatcher.submit(any())).thenReturn(false);
        sampler.maybeSample("请假的流程是什么？", List.of(157L), chunks, 10, "MISS");
        verify(metrics).onQueueDropped();
    }
}
