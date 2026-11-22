package com.rag.kb.retrieval.cache.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.RetrievalCacheEntry;
import com.rag.kb.retrieval.cache.RetrievalCacheKeyGenerator;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * ============================================================================
 * L1 本地缓存 CaffeineLocalCache（P20）
 * ----------------------------------------------------------------------------
 * 定位：单实例高频兜底。同一进程内连续问句（SSE 重试、前端重复点击、
 *       Agent 多轮里相同的检索子问题）直接命中，完全不访问 Redis。
 *
 * 关键设计：
 *   1. 存「编码后的元数据串」而非 HybridChunk 对象：与 L2 同一编码，
 *      命中后走同一套水合逻辑，避免 L1/L2 两条语义分支；
 *   2. TTL 热刷新：Caffeine 的 expireAfterWrite 在 build 时固定，因此每次
 *      读写前比对配置 TTL，变化即重建缓存（清空旧数据，行为可预测）；
 *   3. 失效：docId 维度不建倒排（单实例内存扫描成本低），直接按空间前缀
 *      线性清理，命中规模在 L1 容量内（默认 2000 条）。
 * ============================================================================
 */
@Slf4j
public class CaffeineLocalCache {

    private final RetrievalCacheProperties properties;

    private final RetrievalCacheKeyGenerator keyGenerator;

    /** 当前缓存实例（TTL 变化时整体重建）。 */
    private volatile Cache<String, String> cache;

    /** 当前实例对应的 TTL（秒）。 */
    private volatile long ttlSeconds;

    /**
     * 文档倒排：scope:docId → 命中该文档的 key 集合。
     * <p>L1 是单实例内存结构，按文档精准失效比「整空间清空」命中率损失小得多；
     * 集合随 key 失效/清空同步维护，不做 TTL（缓存条目本身会自然过期）。</p>
     */
    private final Map<String, Set<String>> docIndex = new ConcurrentHashMap<>();

    /**
     * 构造注入。
     *
     * @param properties    缓存配置（热刷新 TTL/容量）
     * @param keyGenerator  key 生成器（空间前缀判断）
     */
    public CaffeineLocalCache(RetrievalCacheProperties properties, RetrievalCacheKeyGenerator keyGenerator) {
        this.properties = properties;
        this.keyGenerator = keyGenerator;
        this.ttlSeconds = properties.effectiveL1TtlSeconds();
        this.cache = build(ttlSeconds);
    }

    /**
     * 读取。
     *
     * @param key 缓存 key
     * @return 编码串（未命中 null）
     */
    public String get(String key) {
        Cache<String, String> current = ensureFresh();
        return current.getIfPresent(key);
    }

    /**
     * 写入（无文档倒排，供单测/无元数据场景使用）。
     *
     * @param key   缓存 key
     * @param value 编码串
     */
    public void put(String key, String value) {
        if (key == null || value == null) {
            return;
        }
        ensureFresh().put(key, value);
    }

    /**
     * 写入并登记文档倒排（生产路径）。
     *
     * @param key     缓存 key
     * @param value   编码串
     * @param scope   空间标识
     * @param entries 分片元数据（用于文档级失效）
     */
    public void put(String key, String value, String scope, List<RetrievalCacheEntry> entries) {
        put(key, value);
        if (entries == null || entries.isEmpty()) {
            return;
        }
        for (RetrievalCacheEntry e : entries) {
            docIndex.computeIfAbsent(docKey(e.docId()), k -> ConcurrentHashMap.newKeySet()).add(key);
        }
    }

    /**
     * 文档级失效（门禁②：导入/覆盖/回滚/回收站/硬删后立即生效）。
     *
     * @param scope 空间标识
     * @param docId 文档 ID
     * @return 清理条数
     */
    public int invalidateDoc(String scope, long docId) {
        // 文档倒排按 docId 全局登记（不按 scope 分片）：同一文档可能出现在
        // 单空间 key（kb-x）与多空间 key（multi-xxxx）两类缓存里，文档内容变更
        // 必须让所有引用它的 key 一起失效，否则多空间用户的缓存会读到旧结果。
        String dk = docKey(docId);
        Set<String> keys = docIndex.remove(dk);
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (String key : new LinkedHashSet<>(keys)) {
            if (cache.getIfPresent(key) != null) {
                n++;
            }
            cache.invalidate(key);
        }
        return n;
    }

    /**
     * 删除单 key。
     *
     * @param key 缓存 key
     */
    public void invalidate(String key) {
        if (key != null) {
            cache.invalidate(key);
        }
    }

    /**
     * 按空间清理（门禁②：文档变更后该空间缓存立即失效）。
     *
     * @param scope 空间标识
     * @return 清理条数
     */
    public int invalidateScope(String scope) {
        String prefix = keyGenerator.scopePrefix(scope);
        List<String> victims = new ArrayList<>();
        for (String key : cache.asMap().keySet()) {
            if (key.startsWith(prefix)) {
                victims.add(key);
            }
        }
        victims.forEach(cache::invalidate);
        // 同步清理倒排，避免 docIndex 随反复失效无限膨胀
        if (!victims.isEmpty()) {
            docIndex.values().forEach(keys -> keys.removeAll(victims));
            docIndex.entrySet().removeIf(e -> e.getValue().isEmpty());
        }
        return victims.size();
    }

    /**
     * 清空全部 L1。
     *
     * @return 清理条数
     */
    public int clear() {
        int size = (int) cache.estimatedSize();
        cache.invalidateAll();
        cache.cleanUp();
        docIndex.clear();
        return size;
    }

    /** 文档倒排条目数（status 展示，排查倒排膨胀）。 */
    public int docIndexSize() {
        return docIndex.size();
    }

    /** 文档倒排 key（全局 docId）。 */
    private String docKey(long docId) {
        return String.valueOf(docId);
    }

    /**
     * 当前条目数。
     *
     * @return 条目数
     */
    public long size() {
        return cache.estimatedSize();
    }

    /**
     * 配置 TTL/容量变化时重建缓存（热刷新生效）。
     *
     * @return 当前缓存实例
     */
    private Cache<String, String> ensureFresh() {
        long want = properties.effectiveL1TtlSeconds();
        if (want == ttlSeconds) {
            return cache;
        }
        synchronized (this) {
            if (want != ttlSeconds) {
                log.info("[RetrievalCache] L1 TTL 热刷新 {}s -> {}s，重建本地缓存", ttlSeconds, want);
                this.ttlSeconds = want;
                this.cache = build(want);
            }
            return cache;
        }
    }

    /**
     * 构建 Caffeine 实例。
     *
     * @param ttl 过期秒数
     * @return 缓存
     */
    private Cache<String, String> build(long ttl) {
        return Caffeine.newBuilder()
                .expireAfterWrite(ttl, TimeUnit.SECONDS)
                .maximumSize(properties.effectiveL1MaxEntries())
                .build();
    }
}