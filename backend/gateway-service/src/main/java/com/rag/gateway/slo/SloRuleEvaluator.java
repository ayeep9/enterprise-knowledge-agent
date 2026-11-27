package com.rag.gateway.slo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * SLO 规则判定器 SloRuleEvaluator（P31 门禁①）
 * ----------------------------------------------------------------------------
 * 按 engine < tenant < kb < model 的顺序叠加覆盖阈值，越具体优先级越高。
 * 所有读取均实时访问 SloProperties（Nacos 热刷新后立即生效）。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class SloRuleEvaluator {

    private final SloProperties properties;

    /** 合并后的有效阈值。 */
    public record EffectiveRule(int p95Ms, int p99Ms, double errorRate, int qps,
                                int slowThresholdMs, String source) {
    }

    /**
     * 解析某请求维度的有效阈值。
     *
     * @param tenantId 租户
     * @param kbId     知识库/空间（可空）
     * @param engine   引擎（可空）
     * @param model    模型（可空）
     * @return 有效阈值与生效来源
     */
    public EffectiveRule resolve(String tenantId, String kbId, String engine, String model) {
        SloProperties.Threshold base = properties.getDefaults();
        int p95 = intOr(base.getP95Ms(), 3000);
        int p99 = intOr(base.getP99Ms(), 6000);
        double errorRate = base.getErrorRate() == null ? 0.2d : base.getErrorRate();
        int qps = intOr(base.getQps(), 200);
        int slow = intOr(base.getSlowMs(), properties.getSlowThresholdMs());

        List<String> applied = new ArrayList<>();
        applied.add("defaults");
        if (engine != null) {
            SloProperties.Threshold t = lookup(properties.getEngines(), engine);
            if (t != null) {
                p95 = intOr(t.getP95Ms(), p95);
                p99 = intOr(t.getP99Ms(), p99);
                errorRate = t.getErrorRate() == null ? errorRate : t.getErrorRate();
                qps = intOr(t.getQps(), qps);
                slow = intOr(t.getSlowMs(), slow);
                applied.add("engine:" + engine);
            }
        }
        if (tenantId != null) {
            SloProperties.Threshold t = lookup(properties.getTenants(), tenantId);
            if (t != null) {
                p95 = intOr(t.getP95Ms(), p95);
                p99 = intOr(t.getP99Ms(), p99);
                errorRate = t.getErrorRate() == null ? errorRate : t.getErrorRate();
                qps = intOr(t.getQps(), qps);
                slow = intOr(t.getSlowMs(), slow);
                applied.add("tenant:" + tenantId);
            }
        }
        if (kbId != null) {
            SloProperties.Threshold t = lookup(properties.getKbs(), kbId);
            if (t != null) {
                p95 = intOr(t.getP95Ms(), p95);
                p99 = intOr(t.getP99Ms(), p99);
                errorRate = t.getErrorRate() == null ? errorRate : t.getErrorRate();
                qps = intOr(t.getQps(), qps);
                slow = intOr(t.getSlowMs(), slow);
                applied.add("kb:" + kbId);
            }
        }
        if (model != null) {
            SloProperties.Threshold t = lookup(properties.getModels(), model);
            if (t != null) {
                p95 = intOr(t.getP95Ms(), p95);
                p99 = intOr(t.getP99Ms(), p99);
                errorRate = t.getErrorRate() == null ? errorRate : t.getErrorRate();
                qps = intOr(t.getQps(), qps);
                slow = intOr(t.getSlowMs(), slow);
                applied.add("model:" + model);
            }
        }
        return new EffectiveRule(p95, p99, errorRate, qps, slow, String.join(">", applied));
    }

    private static SloProperties.Threshold lookup(Map<String, SloProperties.Threshold> map, String key) {
        if (map == null || key == null) {
            return null;
        }
        SloProperties.Threshold direct = map.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, SloProperties.Threshold> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static int intOr(Integer value, int fallback) {
        return value == null ? fallback : value;
    }
}
