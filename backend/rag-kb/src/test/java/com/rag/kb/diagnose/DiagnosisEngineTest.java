package com.rag.kb.diagnose;

import com.rag.agent.toolkit.audit.ToolAuditRepository;
import com.rag.common.lock.LockService;
import com.rag.kb.diagnose.audit.AlarmAuditPublisher;
import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.metric.DiagnoseMetrics;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.DiagnosisRule;
import com.rag.kb.diagnose.rule.MetricAggregator;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 诊断引擎单测（P25 门禁①：异步旁路、单规则异常隔离、开单计数）。 */
class DiagnosisEngineTest {

    private MetricAggregator aggregator;
    private AlarmTicketService ticketService;
    private AlarmAuditPublisher audit;
    private DiagnoseMetrics metrics;
    private DiagnoseProperties properties;
    private LockService lockService;
    private ToolAuditRepository toolAuditRepository;

    @BeforeEach
    void setUp() {
        aggregator = mock(MetricAggregator.class);
        ticketService = mock(AlarmTicketService.class);
        audit = mock(AlarmAuditPublisher.class);
        metrics = mock(DiagnoseMetrics.class);
        properties = new DiagnoseProperties();
        properties.setEnabled(true);
        lockService = mock(LockService.class);
        toolAuditRepository = mock(ToolAuditRepository.class);
        when(toolAuditRepository.count(any(org.springframework.data.jpa.domain.Specification.class))).thenReturn(0L);
    }

    @Test
    void skipsWhenDisabled() {
        properties.setEnabled(false);
        DiagnosisEngine engine = engine(List.of());
        Map<String, Object> result = engine.runOnce(null);
        assertEquals(false, result.get("enabled"));
        assertEquals("disabled", result.get("reason"));
        verify(aggregator, never()).aggregate(any(), any(), any());
    }

    @Test
    void skipsWhenLockNotAcquired() {
        when(lockService.callWithLock(anyString(), any(Duration.class), any(Supplier.class), any(Supplier.class)))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(3)).get());
        DiagnosisEngine engine = engine(List.of());
        Map<String, Object> result = engine.runOnce("kb-a");
        assertEquals("lock", result.get("reason"));
        assertEquals(true, result.get("skipped"));
    }

    @Test
    void ruleFailureDoesNotBreakOtherRules() {
        when(aggregator.aggregate(any(), any(), any())).thenReturn(List.of(snapshot()));
        passThroughLock();
        when(ticketService.createOrMerge(any(RuleFinding.class), any(MetricSnapshot.class), anyString()))
                .thenReturn(Map.of("kind", "created", "ticketId", 1L));
        DiagnosisRule broken = rule("broken", ctx -> {
            throw new IllegalStateException("boom");
        });
        DiagnosisRule healthy = rule("healthy", ctx -> List.of(finding("OK")));
        DiagnosisEngine engine = engine(List.of(broken, healthy));

        Map<String, Object> result = engine.runOnce(null);

        assertEquals(1, result.get("ruleErrors"));
        assertEquals(1, result.get("findings"));
        assertEquals(1, result.get("created"));
        verify(metrics).onTrigger(eq(RootCauseType.LOW_RECALL.name()));
    }

    @Test
    void countsAllTicketKinds() {
        when(aggregator.aggregate(any(), any(), any())).thenReturn(List.of(snapshot()));
        passThroughLock();
        when(ticketService.createOrMerge(any(RuleFinding.class), any(MetricSnapshot.class), anyString()))
                .thenReturn(Map.of("kind", "created"))
                .thenReturn(Map.of("kind", "merged"))
                .thenReturn(Map.of("kind", "suppressed"))
                .thenReturn(Map.of("kind", "dropped"));
        DiagnosisRule rule = rule("multi", ctx -> List.of(finding("A"), finding("B"), finding("C"), finding("D")));
        DiagnosisEngine engine = engine(List.of(rule));

        Map<String, Object> result = engine.runOnce(null);

        assertEquals(4, result.get("findings"));
        assertEquals(1, result.get("created"));
        assertEquals(1, result.get("merged"));
        assertEquals(1, result.get("suppressed"));
        assertEquals(1, result.get("dropped"));
        assertFalse((Boolean) result.get("skipped"));
        assertNotNull(result.get("traceId"));
        verify(metrics).recordRun(org.mockito.ArgumentMatchers.anyLong());
        verify(audit).onEvent(eq(AlarmAuditPublisher.DIAGNOSE_RUN), eq("system"), eq(null), eq("ALL"),
                anyString(), eq(true), anyString());
    }

    @Test
    void aggregationFailureReturnsError() {
        passThroughLock();
        when(aggregator.aggregate(any(), any(), any())).thenThrow(new IllegalStateException("milvus down"));
        DiagnosisEngine engine = engine(List.of());
        Map<String, Object> result = engine.runOnce(null);
        assertEquals("error", result.get("reason"));
        assertTrue(String.valueOf(result.get("error")).contains("milvus down"));
    }

    private void passThroughLock() {
        doAnswer(inv -> ((Supplier<?>) inv.getArgument(2)).get())
                .when(lockService).callWithLock(anyString(), any(Duration.class), any(Supplier.class), any(Supplier.class));
    }

    private DiagnosisEngine engine(List<DiagnosisRule> rules) {
        return new DiagnosisEngine(aggregator, rules, ticketService, audit, metrics, properties,
                lockService, toolAuditRepository);
    }

    private DiagnosisRule rule(String name, java.util.function.Function<DiagnosisContext, List<RuleFinding>> fn) {
        return new DiagnosisRule() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public List<RuleFinding> evaluate(DiagnosisContext context) {
                return fn.apply(context);
            }
        };
    }

    private RuleFinding finding(String rule) {
        return new RuleFinding(rule, RootCauseType.LOW_RECALL, "kb-a", null, null, "sig1",
                0.5, 0.8, "detail", new ArrayList<>(List.of(1L)), "trace-1");
    }

    private MetricSnapshot snapshot() {
        MetricSnapshot s = new MetricSnapshot();
        s.setKbId("kb-a");
        s.setFrom(java.time.LocalDateTime.now().minusMinutes(5));
        s.setTo(java.time.LocalDateTime.now());
        s.setSampleCount(10);
        s.setGroups(new ArrayList<>());
        return s;
    }
}
