package com.rag.kb.diagnose.rule.impl;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.DiagnosisRule;
import com.rag.kb.diagnose.rule.GroupMetric;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;

/**
 * ============================================================================
 * 索引与分化规则 StrategyRules（P25）
 * ----------------------------------------------------------------------------
 * INDEX_ABNORMAL        空召回占比 >= empty-recall-ratio（向量/BM25 索引异常）
 * STRATEGY_DIVERGENCE   不同 strategySig 分组间负反馈占比差值 >= delta
 * AB_GROUP_DIVERGENCE   不同实验组（expId/version）间负反馈占比差值 >= delta
 *                       → 根因 STRATEGY_DIVERGENCE，工单带 expId/version/strategySig，
 *                         可跳转 P23 报表与 P24 反馈样本（门禁⑥）
 * 分化判定同时输出「组内指标」与「最差组」，便于区分全局问题与单组漂移。
 * ============================================================================
 */
public class StrategyRules implements DiagnosisRule {

    @Override
    public String name() {
        return "index-strategy";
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
        if (overall.getEmptyRecallRatio() >= p.getEmptyRecallRatio()) {
            out.add(new RuleFinding("INDEX_ABNORMAL", RootCauseType.INDEX_ABNORMAL, s.getKbId(),
                    null, null, null, p.getEmptyRecallRatio(), overall.getEmptyRecallRatio(),
                    "空召回占比 " + pct(overall.getEmptyRecallRatio()) + "（阈值 "
                            + pct(p.getEmptyRecallRatio()) + "，疑似 Milvus/BM25 索引或召回链路异常）",
                    overall.getTopSampleIds(), overall.getTopTraceId()));
        }
        List<GroupMetric> enough = s.groupsWithEnough(p.effectiveMinSamples());

        Map<String, List<GroupMetric>> byStrategy = new LinkedHashMap<>();
        for (GroupMetric g : enough) {
            if (g.getStrategySig() != null && !g.getStrategySig().isBlank()) {
                byStrategy.computeIfAbsent(g.getStrategySig(), k -> new ArrayList<>()).add(g);
            }
        }
        if (byStrategy.size() >= 2) {
            List<GroupMetric> worst = worstBy(byStrategy, GroupMetric::getNegFeedbackRatio);
            double spread = spread(byStrategy, GroupMetric::getNegFeedbackRatio);
            if (spread >= p.getStrategyDivergenceDelta()) {
                GroupMetric g = worst.get(0);
                out.add(new RuleFinding("STRATEGY_DIVERGENCE", RootCauseType.STRATEGY_DIVERGENCE, s.getKbId(),
                        g.getExpId(), g.getVersion(), g.getStrategySig(), p.getStrategyDivergenceDelta(), spread,
                        "不同策略签名负反馈占比最大差值 " + pct(spread) + "（阈值 "
                                + pct(p.getStrategyDivergenceDelta()) + "）；最差策略 "
                                + g.getStrategySig() + " 负反馈 " + pct(g.getNegFeedbackRatio()),
                        g.getTopSampleIds(), g.getTopTraceId()));
            }
        }

        Map<String, List<GroupMetric>> byExp = new LinkedHashMap<>();
        for (GroupMetric g : enough) {
            if (g.getExpId() != null && !g.getExpId().isBlank() && !"baseline".equalsIgnoreCase(g.getExpId())) {
                byExp.computeIfAbsent(g.getExpId() + "/" + g.getVersion(), k -> new ArrayList<>()).add(g);
            }
        }
        if (byExp.size() >= 2) {
            double spread = spread(byExp, GroupMetric::getNegFeedbackRatio);
            if (spread >= p.getStrategyDivergenceDelta()) {
                GroupMetric g = worstBy(byExp, GroupMetric::getNegFeedbackRatio).get(0);
                out.add(new RuleFinding("AB_GROUP_DIVERGENCE", RootCauseType.STRATEGY_DIVERGENCE, s.getKbId(),
                        g.getExpId(), g.getVersion(), g.getStrategySig(), p.getStrategyDivergenceDelta(), spread,
                        "实验组间负反馈占比最大差值 " + pct(spread) + "（阈值 "
                                + pct(p.getStrategyDivergenceDelta()) + "）；最差组 "
                                + (g.getExpId() + "/" + g.getVersion()) + " 负反馈 " + pct(g.getNegFeedbackRatio()),
                        g.getTopSampleIds(), g.getTopTraceId()));
            }
        }
        return out;
    }

    private double spread(Map<String, List<GroupMetric>> map, ToDoubleFunction<GroupMetric> f) {
        double max = Double.NEGATIVE_INFINITY;
        double min = Double.POSITIVE_INFINITY;
        for (List<GroupMetric> list : map.values()) {
            for (GroupMetric g : list) {
                max = Math.max(max, f.applyAsDouble(g));
                min = Math.min(min, f.applyAsDouble(g));
            }
        }
        return max == Double.NEGATIVE_INFINITY ? 0.0 : max - min;
    }

    private List<GroupMetric> worstBy(Map<String, List<GroupMetric>> map, ToDoubleFunction<GroupMetric> f) {
        List<GroupMetric> all = new ArrayList<>();
        map.values().forEach(all::addAll);
        all.sort((a, c) -> Double.compare(f.applyAsDouble(c), f.applyAsDouble(a)));
        return all;
    }

    private String pct(double v) {
        return Math.round(v * 1000) / 10.0 + "%";
    }
}
