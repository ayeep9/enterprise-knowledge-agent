package com.rag.kb.retrieval.cache;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.impl.CaffeineLocalCache;
import com.rag.rag.retrieve.RetrievalParams;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L1 Caffeine 本地缓存单测（门禁③前半段）。
 */
class CaffeineLocalCacheTest {

    private RetrievalCacheProperties properties;

    private RetrievalCacheKeyGenerator keyGenerator;

    private CaffeineLocalCache l1;

    private final Set<Long> visible = new LinkedHashSet<>(List.of(1L, 2L));

    @BeforeEach
    void setUp() {
        properties = new RetrievalCacheProperties();
        keyGenerator = new RetrievalCacheKeyGenerator(properties);
        l1 = new CaffeineLocalCache(properties, keyGenerator);
    }

    private static RetrievalParams params() {
        return new RetrievalParams(true, 20, 20, "rrf", 60, 0.5, 0.5,
                false, "bge-m3", 5, 20, 3, 30, true, "bge-m3");
    }

    private String key(String scope, String query) {
        return keyGenerator.generate(scope, query, visible, params());
    }

    private static List<RetrievalCacheEntry> entries(long docId, int chunkIndex) {
        return List.of(new RetrievalCacheEntry(docId, chunkIndex, "员工手册.txt",
                0.9, 0.8, 0.7, "both", 0));
    }

    @Test
    @DisplayName("写入后可读，未写为 null")
    void putThenGet() {
        String k1 = key("kb-a", "q1");
        assertNull(l1.get(k1));
        l1.put(k1, "v1");
        assertEquals("v1", l1.get(k1));
        assertEquals(1, l1.size());
    }

    @Test
    @DisplayName("文档级失效：只清理命中该文档的 key")
    void invalidateDoc() {
        String k1 = key("kb-a", "q1");
        String k2 = key("kb-a", "q2");
        l1.put(k1, "v1", "kb-a", entries(11L, 0));
        l1.put(k2, "v2", "kb-a", entries(22L, 0));
        int removed = l1.invalidateDoc("kb-a", 11L);
        assertNull(l1.get(k1));
        assertEquals("v2", l1.get(k2));
        assertEquals(1, removed);
    }

    @Test
    @DisplayName("空间级失效：清理该空间全部 key，不影响其他空间")
    void invalidateScope() {
        String ka = key("kb-a", "q1");
        String kb = key("kb-b", "q1");
        l1.put(ka, "va", "kb-a", entries(11L, 0));
        l1.put(kb, "vb", "kb-b", entries(11L, 0));
        int removed = l1.invalidateScope("kb-a");
        assertNull(l1.get(ka));
        assertEquals("vb", l1.get(kb));
        assertTrue(removed >= 1);
        assertTrue(l1.size() >= 1);
    }

    @Test
    @DisplayName("TTL 热刷新：改动 l1-ttl-seconds 后自动重建缓存（旧条目清空）")
    void ttlChangeRebuilds() {
        String k1 = key("kb-a", "q1");
        l1.put(k1, "v1");
        assertEquals("v1", l1.get(k1));
        properties.setL1TtlSeconds(120);
        assertNull(l1.get(k1), "TTL 变化应重建缓存并清空旧条目");
    }

    @Test
    @DisplayName("clear 清空全部")
    void clearAll() {
        l1.put(key("kb-a", "q1"), "v1");
        l1.put(key("kb-a", "q2"), "v2");
        l1.clear();
        assertEquals(0, l1.size());
    }
}
