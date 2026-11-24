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

/** 索引/分化规则单测（P25 门禁②⑥：索引异常与单组漂移）。 */
class StrategyRulesTest {

    private final StrategyRules rules = new StrategyRules();

    @Test
    void triggersIndexAbnormalOnHighEmptyRecall() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.9);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("INDEX_ABNORMAL", findings.get(0).ruleName());
        assertEquals(RootCauseType.INDEX_ABNORMAL, findings.get(0).rootCause());
    }

    @Test
    void triggersStrategyDivergenceBetweenSignatures() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.0);
        snapshot.setGroups(new ArrayList<>(List.of(
                group("baseline", "baseline", "sig1", 6, 0.0),
                group("baseline", "baseline", "sig2", 6, 0.6))));
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("STRATEGY_DIVERGENCE", findings.get(0).ruleName());
        assertEquals(RootCauseType.STRATEGY_DIVERGENCE, findings.get(0).rootCause());
        assertEquals("sig2", findings.get(0).strategySig());
        assertEquals(0.6, findings.get(0).currentValue(), 1e-9);
    }

    @Test
    void triggersAbGroupDivergenceBetweenExperiments() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.0);
        snapshot.setGroups(new ArrayList<>(List.of(
                group("exp1", "variant-A", "sig1", 6, 0.0),
                group("exp2", "variant-B", "sig1", 6, 0.5))));
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("AB_GROUP_DIVERGENCE", findings.get(0).ruleName());
        assertEquals("exp2", findings.get(0).expId());
        assertEquals("variant-B", findings.get(0).version());
    }

    @Test
    void noDivergenceWhenSpreadBelowDelta() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.0);
        snapshot.setGroups(new ArrayList<>(List.of(
                group("baseline", "baseline", "sig1", 6, 0.10),
                group("baseline", "baseline", "sig2", 6, 0.20))));
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    @Test
    void skipsGroupsWithTooFewSamples() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.0);
        snapshot.setGroups(new ArrayList<>(List.of(
                group("baseline", "baseline", "sig1", 2, 0.0),
                group("baseline", "baseline", "sig2", 2, 0.9))));
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    @Test
    void skipsWhenOverallTooSmall() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(2, 1.0);
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    private MetricSnapshot snapshot(int count, double emptyRecall) {
        MetricSnapshot s = new MetricSnapshot();
        s.setKbId("kb-a");
        GroupMetric overall = new GroupMetric();
        overall.setKbId("kb-a");
        overall.setSampleCount(count);
        overall.setEmptyRecallRatio(emptyRecall);
        overall.setTopSampleIds(List.of(1L));
        overall.setTopTraceId("trace-1");
        s.setOverall(overall);
        s.setSampleCount(count);
        return s;
    }

    private GroupMetric group(String exp, String version, String sig, int count, double neg) {
        GroupMetric g = new GroupMetric();
        g.setKbId("kb-a");
        g.setExpId(exp);
        g.setVersion(version);
        g.setStrategySig(sig);
        g.setSampleCount(count);
        g.setNegFeedbackRatio(neg);
        g.setTopSampleIds(List.of(9L));
        g.setTopTraceId("trace-9");
        return g;
    }
}
