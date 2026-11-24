package com.rag.kb.diagnose.rule.impl;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工具调用异常规则单测（全局工单口径）。 */
class ToolCallRuleTest {

    private final ToolCallRule rules = new ToolCallRule();

    @Test
    void noFindingBelowThreshold() {
        DiagnoseProperties props = new DiagnoseProperties();
        props.setToolFailureCount(3);
        assertTrue(rules.evaluate(new DiagnosisContext(props, emptySnapshot(), 2L, "t")).isEmpty());
    }

    @Test
    void triggersGlobalTicketAtThreshold() {
        DiagnoseProperties props = new DiagnoseProperties();
        props.setToolFailureCount(3);
        List<RuleFinding> findings = rules.evaluate(new DiagnosisContext(props, emptySnapshot(), 5L, "trace-x"));
        assertEquals(1, findings.size());
        RuleFinding f = findings.get(0);
        assertEquals("TOOL_CALL_ERROR", f.ruleName());
        assertEquals(RootCauseType.UNKNOWN, f.rootCause());
        assertEquals(RuleFinding.GLOBAL_SCOPE, f.kbId());
        assertEquals(5.0, f.currentValue(), 1e-9);
        assertEquals("trace-x", f.traceId());
        assertTrue(f.sampleIds().isEmpty());
    }

    private MetricSnapshot emptySnapshot() {
        MetricSnapshot snapshot = new MetricSnapshot();
        snapshot.setKbId("kb-a");
        return snapshot;
    }
}
