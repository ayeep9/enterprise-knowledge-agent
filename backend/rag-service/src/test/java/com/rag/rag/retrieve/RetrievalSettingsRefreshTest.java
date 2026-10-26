package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P8 门禁②⑤：配置热刷新专项单测（不需要 Spring 容器 / 不需要重启）。
 * 覆盖：初始化读取 yml+Environment 默认值、修改 Environment 后 refresh() 立刻生效、
 * 参数无变化时快照等价（不产生抖动）、非法布尔值回退默认不抛异常、
 * 刷新只替换不可变快照且实例不重建（同一 RetrievalSettings 引用）。
 */
class RetrievalSettingsRefreshTest {

    @Test
    void init_readsDefaults() {
        MockEnvironment env = new MockEnvironment();
        RetrievalSettings settings = new RetrievalSettings(env, new RetrievalProperties());
        settings.init();

        RetrievalParams p = settings.current();
        assertTrue(p.hybridEnabled(), "默认开启混合检索");
        assertEquals(20, p.vectorTopK(), "默认向量召回 20");
        assertEquals(20, p.bm25TopK(), "默认 BM25 召回 20");
        assertEquals("rrf", p.fusionStrategy(), "默认 RRF 融合");
        assertEquals("bge-m3", p.rerankModel(), "默认 BGE-M3 重排");
        assertTrue(p.rerankEnabled(), "默认开启重排");
        assertEquals(5, p.rerankTopN());
    }

    @Test
    void refresh_picksUpEnvironmentChangeWithoutRestart() {
        MockEnvironment env = new MockEnvironment();
        RetrievalSettings settings = new RetrievalSettings(env, new RetrievalProperties());
        settings.init();
        RetrievalSettings same = settings;

        // 模拟 Nacos 下发：改 6 个参数
        env.setProperty(RetrievalParams.KEY_HYBRID_ENABLED, "false");
        env.setProperty(RetrievalParams.KEY_VECTOR_TOP_K, "33");
        env.setProperty(RetrievalParams.KEY_BM25_TOP_K, "44");
        env.setProperty(RetrievalParams.KEY_FUSION_STRATEGY, "weighted");
        env.setProperty(RetrievalParams.KEY_FUSION_ALPHA, "0.7");
        env.setProperty(RetrievalParams.KEY_RERANK_TOP_N, "7");

        RetrievalParams p = settings.refresh();
        assertFalse(p.hybridEnabled(), "关闭混合检索应立即生效");
        assertEquals(33, p.vectorTopK());
        assertEquals(44, p.bm25TopK());
        assertEquals("weighted", p.fusionStrategy());
        assertEquals(0.7, p.alpha(), 1e-9);
        assertEquals(7, p.rerankTopN(), "重排截断条数应立即生效");
        assertEquals(same, settings, "刷新不得重建 RetrievalSettings Bean 本身");
        assertNotNull(settings.current());
    }

    @Test
    void refresh_idempotentWhenNothingChanged() {
        MockEnvironment env = new MockEnvironment();
        RetrievalSettings settings = new RetrievalSettings(env, new RetrievalProperties());
        settings.init();
        RetrievalParams a = settings.current();
        RetrievalParams b = settings.refresh();
        assertEquals(a, b, "参数未变时快照应等价（不抖动）");
    }

    @Test
    void illegalValues_fallBackToDefaults() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(RetrievalParams.KEY_HYBRID_ENABLED, "not-a-bool");
        env.setProperty(RetrievalParams.KEY_VECTOR_TOP_K, "abc");
        env.setProperty(RetrievalParams.KEY_FUSION_STRATEGY, "bogus");
        env.setProperty(RetrievalParams.KEY_RERANK_TOP_N, "9999");

        RetrievalSettings settings = new RetrievalSettings(env, new RetrievalProperties());
        RetrievalParams p = settings.refresh();

        assertTrue(p.hybridEnabled(), "非法布尔值回退默认 true");
        assertEquals(20, p.vectorTopK(), "非法整数回退默认");
        assertEquals("rrf", p.fusionStrategy(), "未知融合策略回退 rrf");
        assertEquals(50, p.rerankTopN(), "超界值应收敛到上界 50");
    }

    @Test
    void fixed_ignoresEnvironment() {
        RetrievalProperties props = new RetrievalProperties();
        props.getHybrid().setEnabled(false);
        props.getVector().setTopK(9);
        RetrievalSettings settings = RetrievalSettings.fixed(props);
        RetrievalParams p = settings.current();
        assertFalse(p.hybridEnabled());
        assertEquals(9, p.vectorTopK());
    }
}
