package com.rag.kb.feedback;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.feedback.audit.FeedbackAuditSink;
import com.rag.kb.feedback.config.FeedbackProperties;
import com.rag.kb.feedback.model.FeedbackTypeEnum;
import com.rag.kb.feedback.model.UserFeedback;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.rag.retrieve.HybridChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回流写端：来源标记、字段留痕、日上限、开关（P24 门禁③④）。
 */
class FeedbackReflowWriterTest {

    private DefaultListableBeanFactory factory;

    private FeedbackProperties props;

    private RetrievalSampleRepository repository;

    private FeedbackMetrics metrics;

    @BeforeEach
    void setUp() {
        factory = new DefaultListableBeanFactory();
        props = new FeedbackProperties();
        factory.registerSingleton("feedbackProperties", props);
        factory.registerSingleton("objectMapper", new ObjectMapper());
        factory.registerSingleton("feedbackAuditSink",
                (FeedbackAuditSink) (event, operator, kbId, sessionId, messageId, traceId, detail) -> {
                });
        repository = mock(RetrievalSampleRepository.class);
        metrics = mock(FeedbackMetrics.class);
    }

    private FeedbackReflowWriter writer() {
        return new FeedbackReflowWriter(factory.getBeanProvider(FeedbackProperties.class), repository,
                factory.getBeanProvider(ObjectMapper.class), metrics,
                factory.getBeanProvider(FeedbackAuditSink.class));
    }

    private UserFeedback feedback() {
        HybridChunk chunk = new HybridChunk(157L, 0, "员工手册.txt", "请假流程：先审批。",
                0.9, 0.8, 0.85, "both");
        return new UserFeedback(12L, "msg-1", "kb-alice", "请假的流程是什么？",
                FeedbackTypeEnum.HALLUCINATION, "答案编造", "trace-1", "exp1", "variant-A",
                "strategy-sig", "exp-sig", "MISS", 42, List.of(chunk), "alice", null);
    }

    @Test
    void write_marksSourceAndContext() {
        when(repository.countByKbIdAndSourceAndCreatedAtGreaterThanEqual(anyString(), anyString(), any()))
                .thenReturn(0L);
        when(repository.save(any())).thenAnswer(inv -> {
            RetrievalSampleEntity e = inv.getArgument(0);
            e.setSampleId(99L);
            return e;
        });
        long id = writer().write(feedback());
        assertEquals(99L, id);
        ArgumentCaptor<RetrievalSampleEntity> captor = ArgumentCaptor.forClass(RetrievalSampleEntity.class);
        verify(repository).save(captor.capture());
        RetrievalSampleEntity saved = captor.getValue();
        assertEquals(FeedbackReflowWriter.SOURCE_USER_FEEDBACK, saved.getSource());
        assertEquals("HALLUCINATION", saved.getFeedbackType());
        assertEquals("12", saved.getSessionId());
        assertEquals("msg-1", saved.getMessageId());
        assertEquals("alice", saved.getOperator());
        assertEquals("exp1", saved.getExpId());
        assertEquals("variant-A", saved.getVersion());
        assertEquals("strategy-sig", saved.getStrategySig());
        assertEquals("exp-sig", saved.getExperimentSig());
        assertEquals("MISS", saved.getCacheStatus());
        assertEquals("trace-1", saved.getTraceId());
        assertEquals(42, saved.getLatencyMs());
        assertEquals(1, saved.getHitCount());
        assertNotNull(saved.getFusedJson());
        verify(metrics).onReflow();
    }

    @Test
    void reflowDisabled_skipsWithoutSaving() {
        props.setReflowEnabled(false);
        long id = writer().write(feedback());
        assertEquals(0L, id);
        verify(repository, never()).save(any());
    }

    @Test
    void dailyLimitReached_skipsAndWarns() {
        props.setDailyReflowLimitPerKb(2);
        when(repository.countByKbIdAndSourceAndCreatedAtGreaterThanEqual(eq("kb-alice"),
                eq(FeedbackReflowWriter.SOURCE_USER_FEEDBACK), any())).thenReturn(2L);
        long id = writer().write(feedback());
        assertEquals(0L, id);
        verify(repository, never()).save(any());
    }

    @Test
    void blankExperiment_fallsBackToBaseline() {
        when(repository.countByKbIdAndSourceAndCreatedAtGreaterThanEqual(anyString(), anyString(), any()))
                .thenReturn(0L);
        when(repository.save(any())).thenAnswer(inv -> {
            RetrievalSampleEntity e = inv.getArgument(0);
            e.setSampleId(1L);
            return e;
        });
        UserFeedback f = new UserFeedback(null, null, "kb-alice", "q", FeedbackTypeEnum.DOC_ERROR,
                null, null, null, null, null, null, null, null, null, "bob", null);
        writer().write(f);
        ArgumentCaptor<RetrievalSampleEntity> captor = ArgumentCaptor.forClass(RetrievalSampleEntity.class);
        verify(repository).save(captor.capture());
        assertEquals("baseline", captor.getValue().getExpId());
        assertEquals("baseline", captor.getValue().getVersion());
        assertTrue(captor.getValue().getTraceId().startsWith("feedback-"));
        assertEquals("DOC_ERROR", captor.getValue().getFeedbackType());
    }
}
