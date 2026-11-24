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

/** 反馈/精度规则单测（P25 门禁②：负反馈突增 → HIGH_NEG_FEEDBACK）。 */
class FeedbackRulesTest {

    private final FeedbackRules rules = new FeedbackRules();

    @Test
    void skipsWhenSamplesBelowMinimum() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(2, 0.9, 5.0, 4.0);
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    @Test
    void triggersNegFeedbackOnOverall() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.5, 2.0, 4.0);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("NEG_FEEDBACK_SPIKE", findings.get(0).ruleName());
        assertEquals(RootCauseType.HIGH_NEG_FEEDBACK, findings.get(0).rootCause());
    }

    @Test
    void triggersOnGroupWhenOverallHealthy() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.05, 2.0, 4.0);
        GroupMetric bad = new GroupMetric();
        bad.setKbId("kb-a");
        bad.setExpId("exp1");
        bad.setVersion("variant-A");
        bad.setStrategySig("sig2");
        bad.setSampleCount(6);
        bad.setNegFeedbackRatio(0.6);
        bad.setTopSampleIds(new ArrayList<>(List.of(21L)));
        bad.setTopTraceId("trace-21");
        snapshot.setGroups(new ArrayList<>(List.of(bad)));
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("exp1", findings.get(0).expId());
        assertEquals(RootCauseType.HIGH_NEG_FEEDBACK, findings.get(0).rootCause());
    }

    @Test
    void triggersHighScoreInvalidWhenUsefulnessLow() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.0, 6.0, 2.0);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t"));
        assertEquals(1, findings.size());
        assertEquals("HIGH_SCORE_INVALID", findings.get(0).ruleName());
        assertEquals(RootCauseType.UNKNOWN, findings.get(0).rootCause());
    }

    @Test
    void noFindingsWhenHealthy() {
        DiagnoseProperties props = new DiagnoseProperties();
        MetricSnapshot snapshot = snapshot(10, 0.02, 2.0, 4.5);
        assertTrue(rules.evaluate(new DiagnosisContext(props, snapshot, 0L, "t")).isEmpty());
    }

    private MetricSnapshot snapshot(int count, double neg, double avgHits, double usefulness) {
        MetricSnapshot s = new MetricSnapshot();
        s.setKbId("kb-a");
        GroupMetric overall = new GroupMetric();
        overall.setKbId("kb-a");
        overall.setSampleCount(count);
        overall.setNegFeedbackRatio(neg);
        overall.setAvgHits(avgHits);
        overall.setAvgUsefulness(usefulness);
        overall.setTopSampleIds(new ArrayList<>(List.of(1L)));
        overall.setTopTraceId("trace-1");
        s.setOverall(overall);
        s.setSampleCount(count);
        return s;
    }
}
