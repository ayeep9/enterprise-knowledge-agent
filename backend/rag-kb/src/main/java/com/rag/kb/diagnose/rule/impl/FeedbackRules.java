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
 * 反馈与精度规则 FeedbackRules（P25）
 * ----------------------------------------------------------------------------
 * NEG_FEEDBACK_SPIKE  负反馈（P24 回流样本）占比 >= neg-feedback-ratio
 *                     → 根因 HIGH_NEG_FEEDBACK，可按实验组单独开单
 * HIGH_SCORE_INVALID  命中片数充足但人工有用性均值 <= 阈值
 *                     → 根因 UNKNOWN（规则名区分「高分无效」）
 * ============================================================================
 */
public class FeedbackRules implements DiagnosisRule {

    @Override
    public String name() {
        return "feedback-precision";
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
        boolean overallNeg = overall.getNegFeedbackRatio() >= p.getNegFeedbackRatio();
        if (overallNeg) {
            out.add(finding("NEG_FEEDBACK_SPIKE", RootCauseType.HIGH_NEG_FEEDBACK, s.getKbId(), null, null, null,
                    p.getNegFeedbackRatio(), overall.getNegFeedbackRatio(),
                    "负反馈占比 " + pct(overall.getNegFeedbackRatio()) + "（阈值 " + pct(p.getNegFeedbackRatio())
                            + "，样本 " + overall.getSampleCount() + "）",
                    overall.getTopSampleIds(), overall.getTopTraceId()));
        }
        if (!overallNeg) {
            for (GroupMetric g : s.groupsWithEnough(p.effectiveMinSamples())) {
                if (g.getNegFeedbackRatio() >= p.getNegFeedbackRatio()) {
                    out.add(finding("NEG_FEEDBACK_SPIKE", RootCauseType.HIGH_NEG_FEEDBACK, s.getKbId(),
                            g.getExpId(), g.getVersion(), g.getStrategySig(), p.getNegFeedbackRatio(),
                            g.getNegFeedbackRatio(),
                            "实验组 " + g.groupKey() + " 负反馈占比 " + pct(g.getNegFeedbackRatio())
                                    + "（样本 " + g.getSampleCount() + "）",
                            g.getTopSampleIds(), g.getTopTraceId()));
                }
            }
        }
        if (overall.getAvgUsefulness() >= 0 && overall.getAvgHits() >= p.getHighScoreInvalidMinHits()
                && overall.getAvgUsefulness() <= p.getHighScoreInvalidUsefulness()) {
            out.add(finding("HIGH_SCORE_INVALID", RootCauseType.UNKNOWN, s.getKbId(), null, null, null,
                    p.getHighScoreInvalidUsefulness(), overall.getAvgUsefulness(),
                    "平均命中 " + round(overall.getAvgHits()) + " 片但有用性均值仅 "
                            + round(overall.getAvgUsefulness()) + "（高召回低价值）",
                    overall.getTopSampleIds(), overall.getTopTraceId()));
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
