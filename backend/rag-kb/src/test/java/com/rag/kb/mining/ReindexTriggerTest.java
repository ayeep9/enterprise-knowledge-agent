package com.rag.kb.mining;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.entity.ReindexTaskEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.ReindexTaskRepository;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.rag.doc.DocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P29 门禁④：重索引阈值/幂等指纹/冷却/撤销/失败告警。 */
class ReindexTriggerTest {

    private MiningProperties properties;

    private ReindexTaskRepository taskRepository;

    private RetrievalSampleRepository sampleRepository;

    private DocumentRepository documentRepository;

    private ObjectProvider<DocService> docProvider;

    private ObjectProvider<AlarmTicketService> alarmProvider;

    private MiningAuditSink audit;

    private ReindexTrigger trigger;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new MiningProperties();
        properties.setReindexMinSamples(1);
        properties.setReindexMinHardCases(1);
        properties.setReindexBadRateThreshold(0.1);
        taskRepository = Mockito.mock(ReindexTaskRepository.class);
        sampleRepository = Mockito.mock(RetrievalSampleRepository.class);
        documentRepository = Mockito.mock(DocumentRepository.class);
        docProvider = Mockito.mock(ObjectProvider.class);
        alarmProvider = Mockito.mock(ObjectProvider.class);
        audit = Mockito.mock(MiningAuditSink.class);
        MiningMetrics metrics = new MiningMetrics(Mockito.mock(ObjectProvider.class), false);
        Executor direct = Runnable::run;
        trigger = new ReindexTrigger(properties, taskRepository, sampleRepository, documentRepository,
                docProvider, alarmProvider, metrics, audit, direct);
        when(sampleRepository.findByKbIdAndCreatedAtGreaterThanEqualOrderBySampleIdAsc(eq("kb-a"), any()))
                .thenReturn(List.of(hard(1L), hard(2L)));
        when(taskRepository.save(any(ReindexTaskEntity.class))).thenAnswer(inv -> {
            ReindexTaskEntity task = inv.getArgument(0);
            task.setTaskId(9L);
            return task;
        });
    }

    @Test
    void createsTaskWhenThresholdMet() {
        when(taskRepository.findTopByKbIdOrderByTaskIdDesc("kb-a")).thenReturn(Optional.empty());
        when(taskRepository.countActiveByFingerprint(eq("kb-a"), anyString())).thenReturn(0L);

        Map<String, Object> result = trigger.evaluate("kb-a", "alice", true);

        assertThat(result.get("status")).isEqualTo("CREATED");
        assertThat(result.get("taskId")).isEqualTo(9L);
        verify(taskRepository).save(any(ReindexTaskEntity.class));
        verify(audit).onReindex(anyLong(), eq("kb-a"), eq("MANUAL"), eq("alice"), anyString());
    }

    @Test
    void blocksWhenCooldownActive() {
        ReindexTaskEntity latest = new ReindexTaskEntity();
        latest.setTaskId(8L);
        latest.setCooldownUntil(LocalDateTime.now().plusHours(2));
        when(taskRepository.findTopByKbIdOrderByTaskIdDesc("kb-a")).thenReturn(Optional.of(latest));

        Map<String, Object> result = trigger.evaluate("kb-a", "alice", true);

        assertThat(result.get("status")).isEqualTo("COOLDOWN");
        verify(taskRepository, never()).save(any());
    }

    @Test
    void blocksDuplicateFingerprint() {
        when(taskRepository.findTopByKbIdOrderByTaskIdDesc("kb-a")).thenReturn(Optional.empty());
        when(taskRepository.countActiveByFingerprint(eq("kb-a"), anyString())).thenReturn(1L);

        Map<String, Object> result = trigger.evaluate("kb-a", "alice", false);

        assertThat(result.get("status")).isEqualTo("DUPLICATE");
        verify(taskRepository, never()).save(any());
    }

    @Test
    void skipsWhenSamplesBelowThreshold() {
        when(sampleRepository.findByKbIdAndCreatedAtGreaterThanEqualOrderBySampleIdAsc(eq("kb-a"), any()))
                .thenReturn(List.of());

        Map<String, Object> result = trigger.evaluate("kb-a", "alice", true);

        assertThat(result.get("status")).isEqualTo("SKIP");
    }

    @Test
    void executeMarksFailedAndAlertsWhenDocReindexThrows() {
        ReindexTaskEntity task = new ReindexTaskEntity();
        task.setTaskId(9L);
        task.setKbId("kb-a");
        task.setStatus("PENDING");
        task.setOperator("alice");
        when(taskRepository.findByTaskId(9L)).thenReturn(Optional.of(task));
        when(taskRepository.markRunning(eq(9L), any())).thenReturn(1);
        when(documentRepository.findDocIdsByKbIdAndDeletedAtIsNull("kb-a")).thenReturn(List.of(1L));
        DocService docService = Mockito.mock(DocService.class);
        when(docService.reindexDocument(1L)).thenThrow(new IllegalStateException("milvus down"));
        when(docProvider.getIfAvailable()).thenReturn(docService);
        when(alarmProvider.getIfAvailable()).thenReturn(null);

        trigger.execute(9L);

        verify(taskRepository).finish(eq(9L), eq("FAILED"), anyString(), eq(0), any(), any());
        verify(audit).onReindex(eq(9L), eq("kb-a"), eq("FINISH_FAILED"), eq("alice"), anyString());
    }

    @Test
    void cancelWritesTerminalState() {
        ReindexTaskEntity task = new ReindexTaskEntity();
        task.setTaskId(9L);
        task.setKbId("kb-a");
        task.setStatus("RUNNING");
        when(taskRepository.findByTaskId(9L)).thenReturn(Optional.of(task));
        when(taskRepository.cancel(eq(9L), anyString(), any(), any())).thenReturn(1);

        Map<String, Object> result = trigger.cancel(9L, "kb-a", "alice", "不再需要");

        assertThat(result.get("canceled")).isEqualTo(true);
        verify(audit).onReindex(eq(9L), eq("kb-a"), eq("CANCEL"), eq("alice"), anyString());
    }

    private RetrievalSampleEntity hard(Long id) {
        RetrievalSampleEntity sample = new RetrievalSampleEntity();
        sample.setSampleId(id);
        sample.setKbId("kb-a");
        sample.setQueryText("难例问句" + id);
        sample.setMiningLevel("HIGH");
        sample.setMiningLabel("LOW_SCORE");
        sample.setCreatedAt(LocalDateTime.now());
        return sample;
    }
}
