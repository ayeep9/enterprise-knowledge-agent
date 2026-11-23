package com.rag.rag.retrieve.strategy;

import com.rag.rag.retrieve.strategy.config.RetrievalFusionProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 融合参数读取器单测（P21 门禁②：参数热生效；键兼容与非法值收敛）。
 */
class RetrievalFusionSettingsTest {

    private static RetrievalFusionSettings settings(MockEnvironment env) {
        return new RetrievalFusionSettings(env, new RetrievalFusionProperties());
    }

    @Test
    @DisplayName("无任何配置时取基线默认值（rrf / k=60 / 0.5:0.5 / normalize=true）")
    void defaultsMatchP8Baseline() {
        FusionParam p = settings(new MockEnvironment()).current();
        assertEquals("rrf", p.name());
        assertEquals(60, p.rrfK());
        assertEquals(0.5d, p.vectorWeight(), 1e-9);
        assertEquals(0.5d, p.bm25Weight(), 1e-9);
        assertTrue(p.normalize());
        assertTrue(p.enabledStrategies().isEmpty());
        assertTrue(p.enabled("linear-weight"), "空列表视为全启用");
    }

    @Test
    @DisplayName("别名归一：weighted/linear → linear-weight，RECIPROCAL-RANK → rrf，raw_score → raw")
    void canonicalAliases() {
        assertEquals("linear-weight", RetrievalFusionSettings.canonical("Weighted"));
        assertEquals("linear-weight", RetrievalFusionSettings.canonical("linear"));
        assertEquals("rrf", RetrievalFusionSettings.canonical("RECIPROCAL-RANK"));
        assertEquals("raw", RetrievalFusionSettings.canonical("raw_score"));
        assertEquals("bogus", RetrievalFusionSettings.canonical("bogus"), "未知值原样返回，由工厂降级");
        assertTrue(RetrievalFusionSettings.aliases().contains("weighted->linear-weight"));
    }

    @Test
    @DisplayName("strategy.name 优先于 fusion.name 与历史标量 fusion.strategy")
    void strategyNameKeyWins() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(RetrievalFusionSettings.KEY_NAME_LEGACY, "rrf");
        env.setProperty(RetrievalFusionSettings.KEY_NAME_SIMPLE, "raw");
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "linear-weight");
        assertEquals("linear-weight", settings(env).current().name());
    }

    @Test
    @DisplayName("P8 历史键（fusion.strategy / alpha / beta / rrf-k）仍可读")
    void legacyKeysStillWork() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(RetrievalFusionSettings.KEY_NAME_LEGACY, "weighted");
        env.setProperty(RetrievalFusionSettings.KEY_RRF_K_LEGACY, "30");
        env.setProperty(RetrievalFusionSettings.KEY_VECTOR_WEIGHT_LEGACY, "0.7");
        env.setProperty(RetrievalFusionSettings.KEY_BM25_WEIGHT_LEGACY, "0.3");
        FusionParam p = settings(env).current();
        assertEquals("linear-weight", p.name());
        assertEquals(30, p.rrfK());
        assertEquals(0.7d, p.vectorWeight(), 1e-9);
        assertEquals(0.3d, p.bm25Weight(), 1e-9);
    }

    @Test
    @DisplayName("越界参数按区间截断（k 1..1000，权重 0..10）")
    void clampsOutOfRangeValues() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(RetrievalFusionSettings.KEY_RRF_K, "5000");
        env.setProperty(RetrievalFusionSettings.KEY_VECTOR_WEIGHT, "99");
        env.setProperty(RetrievalFusionSettings.KEY_BM25_WEIGHT, "-1");
        FusionParam p = settings(env).current();
        assertEquals(1000, p.rrfK());
        assertEquals(10.0d, p.vectorWeight(), 1e-9);
        assertEquals(0.0d, p.bm25Weight(), 1e-9);
    }

    @Test
    @DisplayName("非数字参数回退默认值，不抛异常")
    void nonNumericFallsBackToDefault() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(RetrievalFusionSettings.KEY_RRF_K, "abc");
        env.setProperty(RetrievalFusionSettings.KEY_VECTOR_WEIGHT, "NaN");
        FusionParam p = settings(env).current();
        assertEquals(60, p.rrfK());
        assertEquals(0.5d, p.vectorWeight(), 1e-9);
    }

    @Test
    @DisplayName("enabled-strategies 逗号解析并归一别名")
    void parsesEnabledStrategies() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(RetrievalFusionSettings.KEY_ENABLED, "rrf, raw_score");
        FusionParam p = settings(env).current();
        assertEquals(List.of("rrf", "raw"), p.enabledStrategies());
        assertTrue(p.enabled("raw"));
        assertFalse(p.enabled("linear-weight"));
    }

    @Test
    @DisplayName("normalize=false 生效；@ConfigurationProperties 默认值作为兜底")
    void normalizeAndPropertiesFallback() {
        RetrievalFusionProperties props = new RetrievalFusionProperties();
        props.setName("weighted");
        props.setRrfK(30);
        MockEnvironment env = new MockEnvironment();
        env.setProperty(RetrievalFusionSettings.KEY_NORMALIZE, "false");
        FusionParam p = new RetrievalFusionSettings(env, props).current();
        assertEquals("linear-weight", p.name());
        assertEquals(30, p.rrfK());
        assertFalse(p.normalize());
    }
}
