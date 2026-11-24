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
 * 性能规则 PerformanceRules（P25）
 * ----------------------------------------------------------------------------
 * CACHE_HIT_DROP       缓存命中率 <= cache-hit-rate-floor（根因 CACHE_HIT_DROP）
 * QUERY_TIMEOUT_SPIKE  P95 >= p95-latency-ms 或超时占比 >= timeout-ratio
 *                      （根因 QUERY_TIMEOUT_SPIKE）
 * ============================================================================
 */
public class PerformanceRules implements DiagnosisRule {

    @Override
    public String name() {
        return "performance";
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
        if (overall.getCacheHitRate() <= p.getCacheHitRateFloor()) {
            out.add(new RuleFinding("CACHE_HIT_DROP", RootCauseType.CACHE_HIT_DROP, s.getKbId(),
                    null, null, null, p.getCacheHitRateFloor(), overall.getCacheHitRate(),
                    "缓存命中率 " + pct(overall.getCacheHitRate()) + " 低于下限 "
                            + pct(p.getCacheHitRateFloor()) + "（样本 " + overall.getSampleCount() + "）",
                    overall.getTopSampleIds(), overall.getTopTraceId()));
        }
        if (overall.getP95LatencyMs() >= p.getP95LatencyMs() || overall.getTimeoutRatio() >= p.getTimeoutRatio()) {
            out.add(new RuleFinding("TIMEOUT_SPIKE", RootCauseType.QUERY_TIMEOUT_SPIKE, s.getKbId(),
                    null, null, null, p.getP95LatencyMs(), overall.getP95LatencyMs(),
                    "检索 P95=" + overall.getP95LatencyMs() + "ms（阈值 " + p.getP95LatencyMs()
                            + "ms），超时占比 " + pct(overall.getTimeoutRatio())
                            + "（阈值 " + pct(p.getTimeoutRatio()) + "）",
                    overall.getTopSampleIds(), overall.getTopTraceId()));
        }
        return out;
    }

    private String pct(double v) {
        return Math.round(v * 1000) / 10.0 + "%";
    }
}
