package com.rag.kb.diagnose.rule.impl;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.DiagnosisRule;
import com.rag.kb.diagnose.rule.GroupMetric;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 召回质量规则 RecallRules（P25）
 * ----------------------------------------------------------------------------
 * LOW_RECALL        低召回样本占比 >= low-recall-ratio（根因 LOW_RECALL）
 * EXCESSIVE_RECALL  平均命中片数 >= excessive-recall-avg-hits（根因 UNKNOWN，
 *                   规则名可区分「召回过多」，避免污染 LOW_RECALL 归因）
 * ============================================================================
 */
public class RecallRules implements DiagnosisRule {

    @Override
    public String name() {
        return "recall-quality";
    }

    @Override
    public List<RuleFinding> evaluate(DiagnosisContext ctx) {
        List<RuleFinding> out = new ArrayList<>();
        DiagnoseProperties p = ctx.properties();
        MetricSnapshot s = ctx.snapshot();
        GroupMetric overall = s.getOverall();
        if (overall == null || overall.getSampleCount() < p.effectiveMinSamples()) {
            return out;
        }
        boolean overallLow = overall.getLowRecallRatio() >= p.getLowRecallRatio();
        if (overallLow) {
            out.add(finding("LOW_RECALL", RootCauseType.LOW_RECALL, s.getKbId(), null, null, null,
                    p.getLowRecallRatio(), overall.getLowRecallRatio(),
                    "低召回样本占比 " + pct(overall.getLowRecallRatio()) + "（阈值 " + pct(p.getLowRecallRatio())
                            + "，样本 " + overall.getSampleCount() + "）",
                    overall.getTopSampleIds(), overall.getTopTraceId()));
        }
        if (overall.getAvgHits() >= p.getExcessiveRecallAvgHits()) {
            out.add(finding("EXCESSIVE_RECALL", RootCauseType.UNKNOWN, s.getKbId(), null, null, null,
                    p.getExcessiveRecallAvgHits(), overall.getAvgHits(),
                    "平均命中片数 " + round(overall.getAvgHits()) + " 超过阈值 " + round(p.getExcessiveRecallAvgHits())
                            + "（召回过多，稀释精准度）",
                    overall.getTopSampleIds(), overall.getTopTraceId()));
        }
        if (!overallLow) {
            for (GroupMetric g : s.groupsWithEnough(p.effectiveMinSamples())) {
                if (g.getLowRecallRatio() >= p.getLowRecallRatio()) {
                    out.add(finding("LOW_RECALL", RootCauseType.LOW_RECALL, s.getKbId(), g.getExpId(),
                            g.getVersion(), g.getStrategySig(), p.getLowRecallRatio(), g.getLowRecallRatio(),
                            "实验组 " + g.groupKey() + " 低召回占比 " + pct(g.getLowRecallRatio())
                                    + "（样本 " + g.getSampleCount() + "）",
                            g.getTopSampleIds(), g.getTopTraceId()));
                }
            }
        }
        return out;
    }

    private RuleFinding finding(String rule, RootCauseType cause, String kb, String exp, String version,
                                String sig, double threshold, double current, String detail,
                                List<Long> sampleIds, String traceId) {
        return new RuleFinding(rule, cause, kb, exp, version, sig, threshold, current, detail,
                sampleIds == null ? List.of() : sampleIds, traceId);
    }

    private String pct(double v) {
        return Math.round(v * 1000) / 10.0 + "%";
    }

    private String round(double v) {
        return String.valueOf(Math.round(v * 100) / 100.0);
    }
}
