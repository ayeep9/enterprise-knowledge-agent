package com.rag.kb.retrieval.cache;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.rag.retrieve.RetrievalParams;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索缓存 key 生成器单测（P20 硬约束 2 / 门禁①）。
 * <p>验证 key 严格绑定「空间 + 检索参数 + query + 可见集」，任一变化即隔离。</p>
 */
class RetrievalCacheKeyGeneratorTest {

    private RetrievalCacheProperties properties;

    private RetrievalCacheKeyGenerator keyGenerator;

    @BeforeEach
    void setUp() {
        properties = new RetrievalCacheProperties();
        keyGenerator = new RetrievalCacheKeyGenerator(properties);
    }

    private static RetrievalParams params(int vectorTopK, boolean hybrid, double alpha, boolean rerank) {
        return new RetrievalParams(hybrid, vectorTopK, 20, "rrf", 60, alpha, 0.5,
                rerank, "bge-m3", 5, 20, 3, 30, true, "bge-m3");
    }

    private static Set<Long> visible(Long... ids) {
        return new LinkedHashSet<>(List.of(ids));
    }

    @Test
    @DisplayName("相同 query+空间+参数+可见集 → key 完全一致")
    void sameInputsSameKey() {
        RetrievalParams p = params(20, true, 0.5, false);
        String k1 = keyGenerator.generate("kb-a", "请假的流程是什么？", visible(1L, 2L), p);
        String k2 = keyGenerator.generate("kb-a", "请假的流程是什么？", visible(2L, 1L), p);
        assertEquals(k1, k2, "可见集顺序不应影响 key");
        assertTrue(k1.startsWith("kb:retrieval:v1:kb-a:"), "key 应带空间段与前缀");
    }

    @Test
    @DisplayName("topK 变化 → key 变化（门禁①：改参数不命中）")
    void topKChangesKey() {
        String k1 = keyGenerator.generate("kb-a", "q", visible(1L), params(20, true, 0.5, false));
        String k2 = keyGenerator.generate("kb-a", "q", visible(1L), params(30, true, 0.5, false));
        assertNotEquals(k1, k2);
    }

    @Test
    @DisplayName("RRF 权重/混合开关变化 → key 变化")
    void fusionParamsChangeKey() {
        String base = keyGenerator.generate("kb-a", "q", visible(1L), params(20, true, 0.5, false));
        assertNotEquals(base, keyGenerator.generate("kb-a", "q", visible(1L), params(20, true, 0.7, false)));
        assertNotEquals(base, keyGenerator.generate("kb-a", "q", visible(1L), params(20, false, 0.5, false)));
    }

    @Test
    @DisplayName("跨空间 → 空间段不同、key 不互相干扰")
    void crossSpaceIsolated() {
        RetrievalParams p = params(20, true, 0.5, false);
        String k1 = keyGenerator.generate("kb-a", "q", visible(1L), p);
        String k2 = keyGenerator.generate("kb-b", "q", visible(1L), p);
        assertNotEquals(k1, k2);
        assertTrue(keyGenerator.belongsToScope(k1, "kb-a"));
        assertFalse(keyGenerator.belongsToScope(k1, "kb-b"));
    }

    @Test
    @DisplayName("可见集变化（权限变化）→ key 变化，避免跨权限命中")
    void visibleSetChangesKey() {
        RetrievalParams p = params(20, true, 0.5, false);
        String k1 = keyGenerator.generate("kb-a", "q", visible(1L, 2L), p);
        String k2 = keyGenerator.generate("kb-a", "q", visible(1L), p);
        assertNotEquals(k1, k2);
    }

    @Test
    @DisplayName("query 归一化：空白/大小写差异归为同一 key")
    void queryNormalized() {
        RetrievalParams p = params(20, true, 0.5, false);
        String k1 = keyGenerator.generate("kb-a", "  Annual   Leave ", visible(1L), p);
        String k2 = keyGenerator.generate("kb-a", "annual leave", visible(1L), p);
        assertEquals(k1, k2);
        // 语义不同的 query 仍要区分
        assertNotEquals(k1, keyGenerator.generate("kb-a", "annual leaves", visible(1L), p));
    }

    @Test
    @DisplayName("scopeOf：单空间=kbId，多空间=multi-<sha8>，空=none")
    void scopeOfCases() {
        assertEquals("kb-a", keyGenerator.scopeOf(null, List.of("kb-a")));
        assertEquals("kb-a", keyGenerator.scopeOf("kb-a", List.of()));
        assertEquals("none", keyGenerator.scopeOf(null, List.of()));
        String multi = keyGenerator.scopeOf(null, List.of("kb-b", "kb-a"));
        assertTrue(multi.startsWith("multi-"));
        assertEquals(8, multi.substring("multi-".length()).length());
        // 与顺序无关
        assertEquals(multi, keyGenerator.scopeOf(null, List.of("kb-a", "kb-b")));
    }

    @Test
    @DisplayName("scopePrefix 前缀可用于 SCAN 清理")
    void scopePrefixMatchesScope() {
        String prefix = keyGenerator.scopePrefix("kb-a");
        String key = keyGenerator.generate("kb-a", "q", visible(1L), params(20, true, 0.5, false));
        assertTrue(key.startsWith(prefix));
    }

    @Test
    @DisplayName("key 前缀热改 → key 换代（灰度隔离）")
    void keyPrefixIsolatesGenerations() {
        String k1 = keyGenerator.generate("kb-a", "q", visible(1L), params(20, true, 0.5, false));
        properties.setKeyPrefix("kb:retrieval:v2:");
        String k2 = keyGenerator.generate("kb-a", "q", visible(1L), params(20, true, 0.5, false));
        assertNotEquals(k1, k2);
        assertTrue(k2.startsWith("kb:retrieval:v2:v1:"));
    }
}
