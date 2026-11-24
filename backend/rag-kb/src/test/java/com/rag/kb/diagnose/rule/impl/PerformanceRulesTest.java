package com.rag.kb.diagnose.rule.impl;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.GroupMetric;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 性能规则单测（P25 门禁②：命中率暴跌 / 超时飙升）。 */
class PerformanceRulesTest {

    private final PerformanceRules rules = new PerformanceRules();

    @Test
    void triggersCacheHitDrop() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.1, 100L, 0.0);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("CACHE_HIT_DROP", findings.get(0).ruleName());
        assertEquals(RootCauseType.CACHE_HIT_DROP, findings.get(0).rootCause());
    }

    @Test
    void triggersTimeoutByP95() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.9, 9_000L, 0.0);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("TIMEOUT_SPIKE", findings.get(0).ruleName());
        assertEquals(RootCauseType.QUERY_TIMEOUT_SPIKE, findings.get(0).rootCause());
    }

    @Test
    void triggersTimeoutByRatioEvenWhenP95Healthy() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.9, 1_000L, 0.5);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("TIMEOUT_SPIKE", findings.get(0).ruleName());
    }

    @Test
    void noFindingsWhenHealthy() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.8, 500L, 0.0);
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    @Test
    void skipsSmallSamples() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(2, 0.0, 60_000L, 1.0);
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    private MetricSnapshot snapshot(int count, double cacheHit, long p95, double timeoutRatio) {
        MetricSnapshot s = new MetricSnapshot();
        s.setKbId("kb-a");
        GroupMetric overall = new GroupMetric();
        overall.setKbId("kb-a");
        overall.setSampleCount(count);
        overall.setCacheHitRate(cacheHit);
        overall.setP95LatencyMs(p95);
        overall.setTimeoutRatio(timeoutRatio);
        overall.setTopSampleIds(List.of(1L));
        overall.setTopTraceId("trace-1");
        s.setOverall(overall);
        s.setSampleCount(count);
        return s;
    }
}
