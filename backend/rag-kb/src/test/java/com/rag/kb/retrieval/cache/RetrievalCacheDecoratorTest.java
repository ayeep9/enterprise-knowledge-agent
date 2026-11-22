package com.rag.kb.retrieval.cache;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.impl.CaffeineLocalCache;
import com.rag.kb.retrieval.cache.impl.RedisDistributedCache;
import com.rag.kb.retrieval.cache.metric.RetrievalCacheMetrics;
import com.rag.kb.retrieval.cache.store.InMemoryCacheStringStore;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.RetrievalSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 检索缓存装饰器单测（门禁①③：命中/参数隔离/开关灰度/降级）。
 * <p>用内存 Stub 替代 Redis，用 Mock 水合器与仓库隔离外部依赖。</p>
 */
class RetrievalCacheDecoratorTest {

    private RetrievalCacheProperties properties;

    private RetrievalCacheKeyGenerator keyGenerator;

    private RetrievalCacheMetrics metrics;

    private DocumentRepository documentRepository;

    private RetrievalSettings settings;

    private ChunkContentHydrator hydrator;

    private RetrievalCacheDecorator decorator;

    private final Set<Long> visible = new LinkedHashSet<>(List.of(1L, 2L));

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        properties = new RetrievalCacheProperties();
        keyGenerator = new RetrievalCacheKeyGenerator(properties);
        documentRepository = mock(DocumentRepository.class);
        when(documentRepository.findDistinctKbIdsByDocIdIn(any())).thenReturn(List.of("kb-a"));
        settings = mock(RetrievalSettings.class);
        when(settings.current()).thenReturn(params(20, true, 0.5));
        ObjectProvider<MeterRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(null);
        metrics = new RetrievalCacheMetrics(properties, registryProvider);
        hydrator = mock(ChunkContentHydrator.class);
        when(hydrator.hydrate(anyList())).thenAnswer(inv -> {
            List<RetrievalCacheEntry> entries = inv.getArgument(0);
            Map<String, ChunkContentHydrator.HydratedChunk> map = new LinkedHashMap<>();
            for (RetrievalCacheEntry e : entries) {
                map.put(e.id(), new ChunkContentHydrator.HydratedChunk(e.docId(), e.chunkIndex(),
                        e.title(), "正文-" + e.docId() + "-" + e.chunkIndex()));
            }
            return map;
        });
        decorator = build();
    }

    private RetrievalCacheDecorator build() {
        CaffeineLocalCache l1 = new CaffeineLocalCache(properties, keyGenerator);
        RedisDistributedCache l2 = new RedisDistributedCache(properties, keyGenerator, new InMemoryCacheStringStore());
        return new RetrievalCacheDecorator(properties, keyGenerator, l1, l2, hydrator, metrics,
                documentRepository, settings);
    }

    /** 取一个「不启用重排」的参数快照，避免 cache-reranked=false 干扰。 */
    private static RetrievalParams params(int vectorTopK, boolean hybrid, double alpha) {
        return new RetrievalParams(hybrid, vectorTopK, 20, "rrf", 60, alpha, 0.5,
                false, "bge-m3", 5, 20, 3, 30, true, "bge-m3");
    }

    private static List<HybridChunk> chunks(int n) {
        List<HybridChunk> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(new HybridChunk(11L, i, "员工手册.txt", "正文-" + i, 0.9 - i * 0.01, 0.8, 0.7, "both"));
        }
        return list;
    }

    @Test
    @DisplayName("① 相同 query+空间+参数：第二次直接命中，回源只发生一次")
    void missThenHit() {
        AtomicInteger calls = new AtomicInteger();
        List<HybridChunk> first = decorator.retrieve("请假的流程是什么？", visible, () -> {
            calls.incrementAndGet();
            return chunks(3);
        });
        List<HybridChunk> second = decorator.retrieve("请假的流程是什么？", visible, () -> {
            calls.incrementAndGet();
            return chunks(3);
        });
        assertEquals(1, calls.get(), "第二次应命中 L1 不回源");
        assertEquals(3, first.size());
        assertEquals(3, second.size());
        assertEquals("正文-11-0", second.get(0).content(), "命中后需用存储正文水合");
        assertEquals(0, metrics.l1Hits() - 1, "L1 命中计数应为 1");
        assertEquals(1, metrics.misses(), "首次为未命中");
        assertEquals(1, metrics.writes(), "首次写缓存一次");
    }

    @Test
    @DisplayName("① 开关关闭 → 装饰器 bypass，每次都回源（行为回到 P19）")
    void disabledBypass() {
        properties.setEnabled(false);
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            decorator.retrieve("q", visible, () -> {
                calls.incrementAndGet();
                return chunks(2);
            });
        }
        assertEquals(3, calls.get());
        assertEquals(0, metrics.l1Hits());
        assertEquals(0, metrics.writes());
        assertEquals(0, metrics.misses());
    }

    @Test
    @DisplayName("① 检索参数变化 → key 变化，不命中旧缓存")
    void paramChangesMiss() {
        AtomicInteger calls = new AtomicInteger();
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        when(settings.current()).thenReturn(params(30, true, 0.5));
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        assertEquals(2, calls.get(), "topK 变化应换 key 并回源");
    }

    @Test
    @DisplayName("① 跨知识库隔离：不同空间不串缓存")
    void crossKbIsolation() {
        AtomicInteger calls = new AtomicInteger();
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        when(documentRepository.findDistinctKbIdsByDocIdIn(any())).thenReturn(List.of("kb-b"));
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        assertEquals(2, calls.get());
    }

    @Test
    @DisplayName("③ L1 关闭、L2 开启：首次回源写 L2，第二次命中 L2 并回填 L1")
    void l1DisabledL2StillHit() {
        properties.setL1Enabled(false);
        decorator = build();
        AtomicInteger calls = new AtomicInteger();
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        assertEquals(1, calls.get());
        assertEquals(0, metrics.l1Hits());
        assertEquals(1, metrics.l2Hits());
    }

    @Test
    @DisplayName("③ 两级都关闭：装饰器退化为直通（但仍统计未命中）")
    void bothLayersDisabled() {
        properties.setL1Enabled(false);
        properties.setL2Enabled(false);
        decorator = build();
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            decorator.retrieve("q", visible, () -> {
                calls.incrementAndGet();
                return chunks(2);
            });
        }
        assertEquals(2, calls.get());
        assertEquals(0, metrics.writes());
    }

    @Test
    @DisplayName("超大结果集 > max-result-size：不写缓存（防大对象）")
    void oversizedResultNotCached() {
        properties.setMaxResultSize(2);
        decorator = build();
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            decorator.retrieve("q", visible, () -> {
                calls.incrementAndGet();
                return chunks(3);
            });
        }
        assertEquals(2, calls.get());
        assertEquals(2, metrics.skipped(), "两次调用都应跳过缓存");
        assertEquals(0, metrics.writes());
    }

    @Test
    @DisplayName("长 query / 黑名单：跳过缓存，不读不写")
    void blacklistSkips() {
        properties.setBlacklistQueries(List.of("内部机密 工资表"));
        decorator = build();
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            decorator.retrieve("内部机密 工资表", visible, () -> {
                calls.incrementAndGet();
                return chunks(1);
            });
        }
        assertEquals(2, calls.get());
        assertEquals(2, metrics.skipped(), "黑名单 query 每次都跳过缓存");
        assertEquals(0, metrics.writes());
    }

    @Test
    @DisplayName("水合失败（正文取不到）→ 按未命中回源真实检索")
    void hydrationFailureFallsBack() {
        AtomicInteger calls = new AtomicInteger();
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        when(hydrator.hydrate(anyList())).thenReturn(Map.of());
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(2);
        });
        assertEquals(2, calls.get(), "水合不完整应回源而不是返回空正文");
    }

    @Test
    @DisplayName("空结果不写缓存（避免缓存空命中）")
    void emptyResultNotCached() {
        AtomicInteger calls = new AtomicInteger();
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return List.of();
        });
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return chunks(1);
        });
        assertEquals(2, calls.get());
        assertEquals(1, metrics.writes(), "空结果不写缓存，第二次非空结果才写入");
    }

    @Test
    @DisplayName("② 文档级失效后同一 query 必须回源（门禁②单测面）")
    void evictDocForcesReload() {
        AtomicInteger calls = new AtomicInteger();
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return List.of(new HybridChunk(11L, 0, "员工手册.txt", "a", 0.9, 0.8, 0.7, "both"));
        });
        assertEquals("kb-a", decorator.resolveScope(visible));
        decorator.evictDoc("kb-a", 11L);
        decorator.retrieve("q", visible, () -> {
            calls.incrementAndGet();
            return List.of(new HybridChunk(11L, 0, "员工手册.txt", "b", 0.9, 0.8, 0.7, "both"));
        });
        assertEquals(2, calls.get());
    }

    @Test
    @DisplayName("status 统计字段可读（命中率/l1l2/开关）")
    void statsReadable() {
        decorator.retrieve("q", visible, () -> chunks(1));
        decorator.retrieve("q", visible, () -> chunks(1));
        RetrievalCacheDecorator.CacheStats stats = decorator.stats();
        assertTrue(stats.enabled());
        assertTrue(stats.l1Hits() >= 1);
        assertTrue(stats.hitRate() > 0);
        assertEquals(2, stats.misses() + stats.l1Hits());
    }

}
