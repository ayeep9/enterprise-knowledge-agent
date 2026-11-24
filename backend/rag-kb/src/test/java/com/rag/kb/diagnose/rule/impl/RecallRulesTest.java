package com.rag.kb.diagnose.rule.impl;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.GroupMetric;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 召回规则单测（P25 门禁②：召回异常 → LOW_RECALL 根因）。 */
class RecallRulesTest {

    private final RecallRules rules = new RecallRules();

    @Test
    void skipsWhenSamplesBelowMinimum() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(3, 0.9, 2.0);
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    @Test
    void triggersLowRecallOnOverall() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.8, 1.2);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        RuleFinding f = findings.get(0);
        assertEquals("LOW_RECALL", f.ruleName());
        assertEquals(RootCauseType.LOW_RECALL, f.rootCause());
        assertEquals("kb-a", f.kbId());
        assertEquals(0.8, f.currentValue(), 1e-9);
        assertEquals(List.of(1L, 2L), f.sampleIds());
        assertEquals("trace-1", f.traceId());
    }

    @Test
    void triggersExcessiveRecallWithUnknownRootCause() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.1, 9.5);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("EXCESSIVE_RECALL", findings.get(0).ruleName());
        assertEquals(RootCauseType.UNKNOWN, findings.get(0).rootCause());
    }

    @Test
    void triggersOnGroupWhenOverallHealthy() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.1, 1.0);
        GroupMetric bad = group("exp1", "variant-A", "sig2", 6, 0.9);
        snapshot.setGroups(new ArrayList<>(List.of(bad)));
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("exp1", findings.get(0).expId());
        assertEquals("variant-A", findings.get(0).version());
        assertEquals("sig2", findings.get(0).strategySig());
    }

    private MetricSnapshot snapshot(int count, double lowRecall, double avgHits) {
        MetricSnapshot s = new MetricSnapshot();
        s.setKbId("kb-a");
        GroupMetric overall = new GroupMetric();
        overall.setKbId("kb-a");
        overall.setSampleCount(count);
        overall.setLowRecallRatio(lowRecall);
        overall.setAvgHits(avgHits);
        overall.setTopSampleIds(new ArrayList<>(List.of(1L, 2L)));
        overall.setTopTraceId("trace-1");
        s.setOverall(overall);
        s.setSampleCount(count);
        return s;
    }

    private GroupMetric group(String exp, String version, String sig, int count, double lowRecall) {
        GroupMetric g = new GroupMetric();
        g.setKbId("kb-a");
        g.setExpId(exp);
        g.setVersion(version);
        g.setStrategySig(sig);
        g.setSampleCount(count);
        g.setLowRecallRatio(lowRecall);
        g.setTopSampleIds(new ArrayList<>(List.of(11L)));
        g.setTopTraceId("trace-11");
        return g;
    }
}
