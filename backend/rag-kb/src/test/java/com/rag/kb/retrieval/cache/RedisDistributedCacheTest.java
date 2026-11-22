package com.rag.kb.retrieval.cache;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.impl.RedisDistributedCache;
import com.rag.kb.retrieval.cache.store.CacheStringStore;
import com.rag.kb.retrieval.cache.store.InMemoryCacheStringStore;
import com.rag.rag.retrieve.RetrievalParams;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L2 Redis 分布式缓存单测：用 {@link InMemoryCacheStringStore} 作为 StubRedis（硬约束 6）。
 */
class RedisDistributedCacheTest {

    private RetrievalCacheProperties properties;

    private RetrievalCacheKeyGenerator keyGenerator;

    private InMemoryCacheStringStore store;

    private RedisDistributedCache l2;

    private final Set<Long> visible = new LinkedHashSet<>(List.of(1L, 2L));

    @BeforeEach
    void setUp() {
        properties = new RetrievalCacheProperties();
        keyGenerator = new RetrievalCacheKeyGenerator(properties);
        store = new InMemoryCacheStringStore();
        l2 = new RedisDistributedCache(properties, keyGenerator, store);
    }

    private static RetrievalParams params() {
        return new RetrievalParams(true, 20, 20, "rrf", 60, 0.5, 0.5,
                false, "bge-m3", 5, 20, 3, 30, true, "bge-m3");
    }

    private String key(String scope, String query) {
        return keyGenerator.generate(scope, query, visible, params());
    }

    private static List<RetrievalCacheEntry> entries(Long docId, int chunkIndex) {
        return List.of(new RetrievalCacheEntry(docId, chunkIndex, "员工手册.txt",
                0.9, 0.8, 0.7, "both", 0));
    }

    @Test
    @DisplayName("写入后可读，key 计数按前缀统计")
    void putThenGet() {
        String k1 = key("kb-a", "q1");
        assertNull(l2.get(k1));
        l2.put(k1, "v1", "kb-a", entries(11L, 0));
        assertEquals("v1", l2.get(k1));
        assertEquals(1, l2.keyCount());
    }

    @Test
    @DisplayName("文档级失效：按 docId 倒排清理，其他文档 key 保留")
    void invalidateDoc() {
        String k1 = key("kb-a", "q1");
        String k2 = key("kb-a", "q2");
        l2.put(k1, "v1", "kb-a", entries(11L, 0));
        l2.put(k2, "v2", "kb-a", entries(22L, 0));
        int removed = l2.invalidateDoc("kb-a", 11L);
        assertNull(l2.get(k1));
        assertEquals("v2", l2.get(k2));
        assertTrue(removed >= 1);
    }

    @Test
    @DisplayName("空间级失效：倒排 + 前缀兜底双通道（门禁⑤清空单空间）")
    void invalidateScope() {
        String ka = key("kb-a", "q1");
        String kb = key("kb-b", "q1");
        l2.put(ka, "va", "kb-a", entries(11L, 0));
        l2.put(kb, "vb", "kb-b", entries(11L, 0));
        int removed = l2.invalidateScope("kb-a");
        assertNull(l2.get(ka));
        assertEquals("vb", l2.get(kb));
        assertTrue(removed >= 1);
    }

    @Test
    @DisplayName("全局清空")
    void clearAll() {
        l2.put(key("kb-a", "q1"), "v1", "kb-a", entries(11L, 0));
        l2.clearAll();
        assertEquals(0, l2.keyCount());
    }

    @Test
    @DisplayName("存储异常自动降级：不抛异常、计失败数（门禁③容错）")
    void storeFailureDegrades() {
        CacheStringStore broken = new CacheStringStore() {
            @Override
            public String get(String key) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public void set(String key, String value, long ttlSeconds) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public long delete(Collection<String> keys) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public void addToSet(String setKey, Collection<String> members, long ttlSeconds) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public Set<String> setMembers(String setKey) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public long countKeys(String prefix) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public long deleteByPrefix(String prefix) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public Set<String> scanKeys(String prefix) {
                throw new IllegalStateException("redis down");
            }
        };
        RedisDistributedCache degraded = new RedisDistributedCache(properties, keyGenerator, broken);
        assertNull(degraded.get("k1"), "读异常降级为未命中");
        degraded.put("k1", "v1", "kb-a", entries(11L, 0));
        assertEquals(0, degraded.invalidateDoc("kb-a", 11L));
        assertTrue(degraded.failedCount() > 0);
        assertTrue(degraded.lastError() != null && !degraded.lastError().isBlank());
    }

    @Test
    @DisplayName("key 前缀扫描：返回计数摘要（状态/诊断用）")
    void listKeys() {
        l2.put(key("kb-a", "q1"), "v1", "kb-a", entries(11L, 0));
        l2.put(key("kb-a", "q2"), "v2", "kb-a", entries(11L, 0));
        assertEquals(List.of("kb:retrieval:<2 keys>"), l2.listKeys("kb:retrieval:"));
    }
}
