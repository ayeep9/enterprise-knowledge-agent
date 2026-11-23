package com.rag.kb.evaluation.service;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.config.EvaluationProperties;
import com.rag.kb.entity.AnnotationScoreEntity;
import com.rag.kb.entity.AnnotationTicketEntity;
import com.rag.kb.entity.EvaluationTaskEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.AnnotationScoreRepository;
import com.rag.kb.repository.AnnotationTicketRepository;
import com.rag.kb.repository.EvaluationTaskRepository;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 评估服务单测（P23 门禁③④⑤：任务/派单/打分均值/AB 报表/导出/权限）。
 */
class RetrievalEvaluationServiceTest {

    private EvaluationProperties props;

    private EvaluationTaskRepository taskRepository;

    private RetrievalSampleRepository sampleRepository;

    private AnnotationTicketRepository ticketRepository;

    private AnnotationScoreRepository scoreRepository;

    private KbRbacService rbac;

    private RetrievalEvaluationService service;

    @BeforeEach
    void setUp() {
        props = new EvaluationProperties();
        props.setEnabled(true);
        taskRepository = mock(EvaluationTaskRepository.class);
        sampleRepository = mock(RetrievalSampleRepository.class);
        ticketRepository = mock(AnnotationTicketRepository.class);
        scoreRepository = mock(AnnotationScoreRepository.class);
        rbac = mock(KbRbacService.class);

        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("evaluationProperties", props);
        service = new RetrievalEvaluationService(
                factory.getBeanProvider(EvaluationProperties.class),
                taskRepository, sampleRepository, ticketRepository, scoreRepository, rbac,
                factory.getBeanProvider(com.rag.kb.space.KbSpaceService.class),
                factory.getBeanProvider(com.rag.kb.evaluation.audit.EvaluationAuditSink.class),
                factory.getBeanProvider(com.rag.kb.metric.EvaluationMetrics.class),
                factory.getBeanProvider(com.fasterxml.jackson.databind.ObjectMapper.class));
    }

    private static RetrievalSampleEntity sample(long id, String kbId, String expId, String version) {
        RetrievalSampleEntity s = new RetrievalSampleEntity();
        s.setSampleId(id);
        s.setKbId(kbId);
        s.setExpId(expId);
        s.setVersion(version);
        s.setQueryText("请假的流程是什么？");
        s.setCacheStatus("MISS");
        s.setLatencyMs(100);
        s.setHitCount(2);
        s.setCreatedAt(LocalDateTime.now());
        return s;
    }

    private static EvaluationTaskEntity task(long id, String kbId) {
        EvaluationTaskEntity t = new EvaluationTaskEntity();
        t.setTaskId(id);
        t.setTaskName("任务A");
        t.setKbId(kbId);
        t.setStatus(RetrievalEvaluationService.TASK_ACTIVE);
        t.setSampleLimit(100);
        t.setCreatedBy("alice");
        t.setCreatedAt(LocalDateTime.now());
        t.setUpdatedAt(LocalDateTime.now());
        return t;
    }

    private static AnnotationScoreEntity score(long sampleId, String annotator, int r, int p, int u, boolean bad) {
        AnnotationScoreEntity s = new AnnotationScoreEntity();
        s.setScoreId(sampleId * 10 + annotator.hashCode() % 7);
        s.setSampleId(sampleId);
        s.setAnnotator(annotator);
        s.setRecallScore(r);
        s.setPrecisionScore(p);
        s.setUsefulnessScore(u);
        s.setBadSample(bad);
        s.setCreatedAt(LocalDateTime.now());
        return s;
    }

    @Test
    void createTaskRequiresPlatformAdmin() {
        when(rbac.isPlatformAdmin("bob")).thenReturn(false);
        BizException e = assertThrows(BizException.class,
                () -> service.createTask("bob", "任务A", "kb-a", null, 10, null));
        assertEquals(ErrorCode.FORBIDDEN.getCode(), e.getErrorCode().getCode());
        verify(taskRepository, never()).save(any());
    }

    @Test
    void createTaskBindsUnboundSamples() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        when(taskRepository.save(any())).thenAnswer(inv -> {
            EvaluationTaskEntity t = inv.getArgument(0);
            t.setTaskId(7L);
            return t;
        });
        List<RetrievalSampleEntity> unbound = new ArrayList<>(List.of(
                sample(11L, "kb-a", "baseline", "baseline"),
                sample(12L, "kb-a", "baseline", "baseline")));
        when(sampleRepository.findByKbIdAndTaskIdIsNullOrderBySampleIdDesc(eq("kb-a"), any()))
                .thenReturn(unbound);
        when(sampleRepository.bindTask(eq(7L), anyCollection())).thenReturn(2);

        Map<String, Object> view = service.createTask("alice", "任务A", "kb-a", "exp1", 100, "备注");

        assertEquals(7L, view.get("taskId"));
        assertEquals(RetrievalEvaluationService.TASK_ACTIVE, view.get("status"));
        assertEquals("exp1", view.get("expId"));
        assertEquals(2, view.get("boundSamples"));
        assertTrue(String.valueOf(view.get("traceId")).startsWith("evaluation-"));
    }

    @Test
    void assignRejectsAssigneeBelowEditor() {
        props.setAnnotationEnabled(true);
        when(taskRepository.findByTaskId(7L)).thenReturn(Optional.of(task(7L, "kb-a")));
        when(rbac.roleOf("kb-a", "bob")).thenReturn(KbRole.READER);

        BizException e = assertThrows(BizException.class,
                () -> service.assign("alice", 7L, List.of(11L), "bob"));
        assertEquals(ErrorCode.EVAL_TICKET_INVALID.getCode(), e.getErrorCode().getCode());
        assertTrue(e.getMessage().contains("EDITOR"));
    }

    @Test
    void assignIsIdempotentPerSampleAndAssignee() {
        when(taskRepository.findByTaskId(7L)).thenReturn(Optional.of(task(7L, "kb-a")));
        when(rbac.roleOf("kb-a", "carol")).thenReturn(KbRole.EDITOR);
        RetrievalSampleEntity s = sample(11L, "kb-a", "baseline", "baseline");
        s.setTaskId(7L);
        when(sampleRepository.findBySampleIdIn(anyCollection())).thenReturn(List.of(s));
        AnnotationTicketEntity existing = new AnnotationTicketEntity();
        existing.setTicketId(3L);
        existing.setTaskId(7L);
        existing.setSampleId(11L);
        existing.setAssignee("carol");
        existing.setStatus(RetrievalEvaluationService.TICKET_PENDING);
        when(ticketRepository.findBySampleIdAndAssignee(11L, "carol")).thenReturn(Optional.of(existing));

        Map<String, Object> view = service.assign("alice", 7L, List.of(11L), "carol");

        assertEquals(1, view.get("assigned"));
        assertEquals(List.of(), view.get("skipped"));
        verify(ticketRepository).save(existing);
    }

    @Test
    void submitScoreRejectsOutOfRange() {
        BizException e = assertThrows(BizException.class,
                () -> service.submitScore("carol", 11L, 6, 3, 3, null, false, null));
        assertEquals(ErrorCode.EVAL_SCORE_INVALID.getCode(), e.getErrorCode().getCode());
        assertTrue(e.getMessage().contains("召回完整性"));
        verify(sampleRepository, never()).findById(any());
    }

    @Test
    void submitScoreRejectsReaderWithoutWriterRole() {
        RetrievalSampleEntity s = sample(11L, "kb-a", "baseline", "baseline");
        when(sampleRepository.findById(11L)).thenReturn(Optional.of(s));
        when(ticketRepository.findBySampleIdAndAssignee(11L, "bob"))
                .thenReturn(Optional.of(new AnnotationTicketEntity()));
        when(scoreRepository.findBySampleIdOrderByScoreIdAsc(11L)).thenReturn(List.of());
        org.mockito.Mockito.doThrow(new BizException(ErrorCode.FORBIDDEN, "需要 EDITOR，当前 READER"))
                .when(rbac).require(eq("kb-a"), eq("bob"), eq(KbRole.EDITOR), anyBoolean(), anyString(), anyString());

        BizException e = assertThrows(BizException.class,
                () -> service.submitScore("bob", 11L, 5, 5, 5, null, false, null));
        assertEquals(ErrorCode.FORBIDDEN.getCode(), e.getErrorCode().getCode());
        verify(scoreRepository, never()).save(any());
    }

    @Test
    void submitScoreAggregatesMultipleAnnotators() {
        RetrievalSampleEntity s = sample(11L, "kb-a", "baseline", "baseline");
        when(sampleRepository.findById(11L)).thenReturn(Optional.of(s));
        AnnotationTicketEntity ticket = new AnnotationTicketEntity();
        ticket.setTicketId(3L);
        ticket.setStatus(RetrievalEvaluationService.TICKET_PENDING);
        when(ticketRepository.findBySampleIdAndAssignee(11L, "carol")).thenReturn(Optional.of(ticket));
        when(scoreRepository.findBySampleIdAndAnnotator(11L, "carol")).thenReturn(Optional.empty());
        when(scoreRepository.save(any())).thenAnswer(inv -> {
            AnnotationScoreEntity entity = inv.getArgument(0);
            entity.setScoreId(99L);
            return entity;
        });
        when(scoreRepository.findBySampleIdOrderByScoreIdAsc(11L)).thenReturn(List.of(
                score(11L, "carol", 5, 4, 5, true),
                score(11L, "dave", 3, 4, 3, false)));

        Map<String, Object> view = service.submitScore("carol", 11L, 5, 4, 5, "ok", true, "hallucination");

        assertEquals(2, view.get("annotators"));
        @SuppressWarnings("unchecked")
        Map<String, Object> avg = (Map<String, Object>) view.get("sampleAvg");
        assertEquals(4.0, avg.get("recall"));
        assertEquals(4.0, avg.get("precision"));
        assertEquals(4.0, avg.get("usefulness"));
        assertEquals("HALLUCINATION", view.get("badType"));
        assertEquals(RetrievalEvaluationService.TICKET_SUBMITTED, ticket.getStatus());
    }

    @Test
    void reportSplitsBaselineAndVariantGroups() {
        RetrievalSampleEntity baseline = sample(1L, "kb-a", "exp1", "baseline");
        baseline.setCacheStatus("MISS");
        RetrievalSampleEntity variant = sample(2L, "kb-a", "exp1", "variant-A");
        variant.setCacheStatus("HIT_L1");
        when(sampleRepository.findByKbIdAndExpIdOrderBySampleIdAsc("kb-a", "exp1"))
                .thenReturn(List.of(baseline, variant));
        when(scoreRepository.findBySampleIdInOrderBySampleIdAsc(anyCollection())).thenReturn(List.of(
                score(1L, "carol", 3, 3, 2, true),
                score(2L, "carol", 5, 5, 5, false)));

        Map<String, Object> report = service.report("carol", null, "kb-a", "exp1");

        assertEquals(2, report.get("totalSamples"));
        assertEquals(2, report.get("groupCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = (List<Map<String, Object>>) report.get("groups");
        assertEquals("baseline", groups.get(0).get("version"));
        assertEquals("variant-A", groups.get(1).get("version"));
        assertEquals(1.0, groups.get(0).get("badSampleRate"));
        assertEquals(0.0, groups.get(1).get("badSampleRate"));
        assertEquals(1.0, groups.get(1).get("cacheHitRate"));
        assertEquals(3.0, groups.get(0).get("avgRecall"));
        assertEquals(5.0, groups.get(1).get("avgRecall"));
    }

    @Test
    void exportCsvRequiresPlatformAdmin() {
        when(taskRepository.findByTaskId(7L)).thenReturn(Optional.of(task(7L, "kb-a")));
        when(rbac.isPlatformAdmin("bob")).thenReturn(false);
        BizException e = assertThrows(BizException.class, () -> service.exportCsv("bob", 7L));
        assertEquals(ErrorCode.FORBIDDEN.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void exportCsvWritesHeaderAndEscapesCommas() {
        when(taskRepository.findByTaskId(7L)).thenReturn(Optional.of(task(7L, "kb-a")));
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        RetrievalSampleEntity s = sample(11L, "kb-a", "exp1", "variant-A");
        s.setQueryText("请假,流程\"是什么\"");
        s.setStrategySig("sig-s");
        s.setExperimentSig("sig-e");
        s.setTraceId("trace-1");
        when(sampleRepository.findByTaskIdOrderBySampleIdAsc(7L)).thenReturn(List.of(s));

        String csv = service.exportCsv("alice", 7L);

        assertTrue(csv.startsWith("sampleId,kbId,expId,version,query,"));
        assertTrue(csv.contains("\"请假,流程\"\"是什么\"\"\""));
        assertTrue(csv.contains("sig-s"));
        assertTrue(csv.contains("HIT") || csv.contains("MISS"));
        byte[] bytes = service.csvBytes(csv);
        assertEquals((byte) 0xEF, bytes[0]);
        assertEquals((byte) 0xBB, bytes[1]);
        assertEquals((byte) 0xBF, bytes[2]);
    }
}
