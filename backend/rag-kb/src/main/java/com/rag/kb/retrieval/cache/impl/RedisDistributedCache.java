package com.rag.kb.retrieval.cache.impl;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.RetrievalCacheEntry;
import com.rag.kb.retrieval.cache.RetrievalCacheKeyGenerator;
import com.rag.kb.retrieval.cache.store.CacheStringStore;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * L2 分布式缓存 RedisDistributedCache（P20）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 多实例共享检索结果元数据（key 由 {@link RetrievalCacheKeyGenerator} 生成）；
 *   2. 维护两个倒排集合用于「精准失效」：
 *        {prefix}keys:{scope}                → 该空间全部缓存 key（空间级失效）
 *        {prefix}docidx:{docId}              → 命中该文档的缓存 key（文档级失效，跨 scope 全局）
 *      文档倒排刻意不按 scope 分片：同一文档会同时出现在单空间 key（kb-x）与
 *      多空间 key（multi-xxxx）两类缓存中，内容变更必须让两者一起失效。
 *      集合 TTL = L2 TTL × 2，避免倒排比数据活得更久；
 *   3. Redis 不可用时不抛错（缓存是加速层，检索必须继续）：
 *      failedCount/lastError 对外暴露，便于门禁与运维判读。
 *
 * 门禁②：导入成功、覆盖上传、快照回滚、移入回收站、硬删 → 文档级失效；
 * 门禁⑤：空间级清空 / 全局清空。
 * ============================================================================
 */
@Slf4j
public class RedisDistributedCache {

    /** 空间倒排集合前缀段。 */
    private static final String IDX_KEYS = "keys:";

    /** 文档倒排集合前缀段。 */
    private static final String IDX_DOC = "docidx:";

    private final RetrievalCacheProperties properties;

    private final RetrievalCacheKeyGenerator keyGenerator;

    private final CacheStringStore store;

    private final AtomicLong failedCount = new AtomicLong();

    private volatile String lastError;

    /**
     * 构造注入。
     *
     * @param properties   缓存配置
     * @param keyGenerator key 生成器
     * @param store        字符串存储（生产为 Redis，单测为内存 Stub）
     */
    public RedisDistributedCache(RetrievalCacheProperties properties,
                                 RetrievalCacheKeyGenerator keyGenerator,
                                 CacheStringStore store) {
        this.properties = properties;
        this.keyGenerator = keyGenerator;
        this.store = store;
    }

    /**
     * 读取编码串。
     *
     * @param key 缓存 key
     * @return 编码串（未命中/异常 null）
     */
    public String get(String key) {
        try {
            return store.get(key);
        } catch (Exception e) {
            onFailure("get", e);
            return null;
        }
    }

    /**
     * 写入并登记倒排集合。
     *
     * @param key     缓存 key
     * @param value   编码串
     * @param scope   空间标识
     * @param entries 分片元数据（用于文档级倒排）
     */
    public void put(String key, String value, String scope, List<RetrievalCacheEntry> entries) {
        if (key == null || value == null) {
            return;
        }
        long ttl = properties.effectiveL2TtlSeconds();
        try {
            store.set(key, value, ttl);
            store.addToSet(indexKeysKey(scope), List.of(key), ttl * 2);
            Set<Long> docIds = new LinkedHashSet<>();
            if (entries != null) {
                for (RetrievalCacheEntry e : entries) {
                    docIds.add(e.docId());
                }
            }
            for (Long docId : docIds) {
                store.addToSet(indexDocKey(docId), List.of(key), ttl * 2);
            }
        } catch (Exception e) {
            onFailure("put", e);
        }
    }

    /**
     * 文档级失效（门禁②）。
     *
     * @param scope 空间标识（null/空时按全局文档索引处理，见实现说明）
     * @param docId 文档 ID
     * @return 删除的 key 数量
     */
    public int invalidateDoc(String scope, long docId) {
        if (docId <= 0) {
            return 0;
        }
        try {
            String idxKey = indexDocKey(docId);
            Set<String> keys = store.setMembers(idxKey);
            int deleted = (int) store.delete(keys);
            store.delete(List.of(idxKey));
            return deleted;
        } catch (Exception e) {
            onFailure("invalidateDoc", e);
            return 0;
        }
    }

    /**
     * 空间级失效（门禁⑤：清空单空间缓存）。
     *
     * @param scope 空间标识
     * @return 删除的 key 数量
     */
    public int invalidateScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return 0;
        }
        try {
            String idxKey = indexKeysKey(scope);
            Set<String> keys = new LinkedHashSet<>(store.setMembers(idxKey));
            // 兜底：倒排集合缺失/过期时按前缀扫描（保证失效不依赖倒排完整性）
            keys.addAll(storeKeysByPrefix(keyGenerator.scopePrefix(scope)));
            int deleted = (int) store.delete(keys);
            store.delete(List.of(idxKey));
            log.info("[RetrievalCache] L2 空间级失效 scope={} keys={}", scope, deleted);
            return deleted;
        } catch (Exception e) {
            onFailure("invalidateScope", e);
            return 0;
        }
    }

    /**
     * 全局清空（门禁⑤：清空全局缓存）。
     *
     * @return 删除的 key 数量
     */
    public int clearAll() {
        try {
            long deleted = store.deleteByPrefix(properties.effectiveKeyPrefix());
            log.info("[RetrievalCache] L2 全局清空 prefix={} deleted={}", properties.effectiveKeyPrefix(), deleted);
            return (int) deleted;
        } catch (Exception e) {
            onFailure("clearAll", e);
            return 0;
        }
    }

    /**
     * 当前 L2 key 数量（状态接口用，SCAN 有上限）。
     *
     * @return 数量
     */
    public long keyCount() {
        try {
            return store.countKeys(properties.effectiveKeyPrefix());
        } catch (Exception e) {
            onFailure("keyCount", e);
            return 0L;
        }
    }

    /**
     * 失效失败累计次数。
     *
     * @return 次数
     */
    public long failedCount() {
        return failedCount.get();
    }

    /**
     * 最近一次失败原因。
     *
     * @return 原因（无失败 null）
     */
    public String lastError() {
        return lastError;
    }

    /**
     * 按前缀取 key（受 store SCAN 上限保护）。
     *
     * @param prefix 前缀
     * @return key 集合
     */
    private Set<String> storeKeysByPrefix(String prefix) {
        try {
            Set<String> keys = store.scanKeys(prefix);
            return keys == null ? new LinkedHashSet<>() : new LinkedHashSet<>(keys);
        } catch (Exception e) {
            onFailure("scanKeys", e);
            return new LinkedHashSet<>();
        }
    }

    /**
     * 空间倒排集合 key。
     *
     * @param scope 空间标识
     * @return key
     */
    private String indexKeysKey(String scope) {
        return properties.effectiveKeyPrefix() + IDX_KEYS + (scope == null || scope.isBlank() ? "none" : scope);
    }

    /**
     * 文档倒排集合 key（全局 docId）。
     *
     * @param docId 文档 ID
     * @return key
     */
    private String indexDocKey(long docId) {
        return properties.effectiveKeyPrefix() + IDX_DOC + docId;
    }

    /** 记录失败并降级。 */
    private void onFailure(String op, Exception e) {
        failedCount.incrementAndGet();
        lastError = op + " -> " + e.getClass().getSimpleName() + ": " + e.getMessage();
        log.warn("[RetrievalCache] L2 Redis {} 失败，本次按未命中降级: {}", op, e.getMessage());
    }

    /**
     * 直接按前缀删除（空间失效兜底）。
     *
     * @param prefix 前缀
     * @return 删除数量
     */
    public int deleteByPrefix(String prefix) {
        try {
            return (int) store.deleteByPrefix(prefix);
        } catch (Exception e) {
            onFailure("deleteByPrefix", e);
            return 0;
        }
    }

    /**
     * 列出若干 key（测试/诊断用，受 SCAN 上限保护）。
     *
     * @param prefix 前缀
     * @return key 列表
     */
    public List<String> listKeys(String prefix) {
        List<String> out = new ArrayList<>();
        try {
            long count = store.countKeys(prefix);
            if (count > 0) {
                out.add(prefix + "<" + count + " keys>");
            }
        } catch (Exception e) {
            onFailure("listKeys", e);
        }
        return out;
    }
}
