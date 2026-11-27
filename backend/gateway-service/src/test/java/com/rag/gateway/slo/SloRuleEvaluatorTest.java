package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SLO 多维度阈值匹配单测（P31 门禁①）：默认值、租户/空间/引擎/模型逐级覆盖、Nacos 热改即时生效。
 */
class SloRuleEvaluatorTest {

    private SloProperties properties;

    private SloRuleEvaluator evaluator;

    @BeforeEach
    void setUp() {
        properties = new SloProperties();
        evaluator = new SloRuleEvaluator(properties);
    }

    @Test
    @DisplayName("未配置任何覆盖时使用 defaults，来源标记 defaults")
    void defaultsApply() {
        SloRuleEvaluator.EffectiveRule rule = evaluator.resolve(null, null, null, null);
        assertThat(rule.p95Ms()).isEqualTo(3000);
        assertThat(rule.p99Ms()).isEqualTo(6000);
        assertThat(rule.errorRate()).isEqualTo(0.2d);
        assertThat(rule.qps()).isEqualTo(200);
        assertThat(rule.slowThresholdMs()).isEqualTo(800);
        assertThat(rule.source()).isEqualTo("defaults");
    }

    @Test
    @DisplayName("租户覆盖只改配置字段，其余字段沿用 defaults")
    void tenantPartialOverride() {
        SloProperties.Threshold t = new SloProperties.Threshold();
        t.setP95Ms(1000);
        t.setQps(30);
        properties.getTenants().put("tenant-a", t);

        SloRuleEvaluator.EffectiveRule rule = evaluator.resolve("tenant-a", null, null, null);
        assertThat(rule.p95Ms()).isEqualTo(1000);
        assertThat(rule.qps()).isEqualTo(30);
        assertThat(rule.p99Ms()).isEqualTo(6000);
        assertThat(rule.slowThresholdMs()).isEqualTo(800);
        assertThat(rule.source()).isEqualTo("defaults>tenant:tenant-a");
    }

    @Test
    @DisplayName("空间阈值覆盖租户，模型阈值最高优先")
    void layeredOverrideOrder() {
        SloProperties.Threshold engine = new SloProperties.Threshold();
        engine.setP95Ms(5000);
        properties.getEngines().put("spring-ai-alibaba", engine);
        SloProperties.Threshold tenant = new SloProperties.Threshold();
        tenant.setP95Ms(4000);
        properties.getTenants().put("tenant-a", tenant);
        SloProperties.Threshold kb = new SloProperties.Threshold();
        kb.setP95Ms(3000);
        kb.setSlowMs(500);
        properties.getKbs().put("kb-1", kb);
        SloProperties.Threshold model = new SloProperties.Threshold();
        model.setP95Ms(1000);
        properties.getModels().put("sa-main", model);

        SloRuleEvaluator.EffectiveRule rule =
                evaluator.resolve("tenant-a", "kb-1", "spring-ai-alibaba", "sa-main");
        assertThat(rule.p95Ms()).isEqualTo(1000);
        assertThat(rule.slowThresholdMs()).isEqualTo(500);
        assertThat(rule.source()).isEqualTo("defaults>engine:spring-ai-alibaba>tenant:tenant-a>kb:kb-1>model:sa-main");
    }

    @Test
    @DisplayName("引擎键大小写不敏感")
    void engineKeyCaseInsensitive() {
        SloProperties.Threshold engine = new SloProperties.Threshold();
        engine.setErrorRate(0.05d);
        properties.getEngines().put("Spring-AI-Alibaba", engine);
        assertThat(evaluator.resolve(null, null, "spring-ai-alibaba", null).errorRate()).isEqualTo(0.05d);
    }

    @Test
    @DisplayName("Nacos 热刷新后阈值立即改变（同一实例）")
    void hotRefresh() {
        SloRuleEvaluator.EffectiveRule before = evaluator.resolve("tenant-b", null, null, null);
        assertThat(before.p95Ms()).isEqualTo(3000);
        SloProperties.Threshold t = new SloProperties.Threshold();
        t.setP95Ms(120);
        properties.getTenants().put("tenant-b", t);
        assertThat(evaluator.resolve("tenant-b", null, null, null).p95Ms()).isEqualTo(120);
    }
}
