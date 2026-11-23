package com.rag.kb.retrieval.cache;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.impl.CaffeineLocalCache;
import com.rag.kb.retrieval.cache.impl.RedisDistributedCache;
import com.rag.kb.retrieval.cache.metric.RetrievalCacheMetrics;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.RetrievalSettings;
import com.rag.rag.retrieve.experiment.ExperimentContext;
import com.rag.rag.retrieve.experiment.ExperimentMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * ============================================================================
 * 检索缓存装饰器 RetrievalCacheDecorator（P20 核心）
 * ----------------------------------------------------------------------------
 * 定位（硬约束 1）：**装饰器，不是检索链路的一部分**。P8 的 HybridRetriever /
 * RRF 融合 / 重排 / 降级熔断一行未改；本类由切面在调用前后包裹，
 * 开关关闭时直接 {@code return loader.get()}，行为与 P19 完全一致。
 *
 * 读路径（门禁①③）：
 *   L1(Caffeine) 命中 → 解码 → 水合正文 → 返回（不访问 Redis）
 *   L1 未命中 → L2(Redis) 命中 → 解码 → 水合 → 回填 L1 → 返回
 *   都未命中 → 真实检索 → 结果满足缓存条件则写 L2 + L1
 *
 * 不缓存（skip，不计入命中率分母）：
 *   - query 空 / 超长 / 命中黑名单；
 *   - 重排开启且 cache-reranked=false；
 *   - 结果分片数 > max-result-size；
 *   - 结果为空（空结果缓存会放大「新文档刚导入、缓存仍是空」的错觉）。
 *
 * 失效（门禁②⑤）：
 *   {@link #evictDoc(String, long)} 文档级 / {@link #evictScope(String)} 空间级 /
 *   {@link #clearAll()} 全局；L1 与 L2 同时清理。
 * ============================================================================
 */
@Slf4j
public class RetrievalCacheDecorator {

    private final RetrievalCacheProperties properties;

    private final RetrievalCacheKeyGenerator keyGenerator;

    private final CaffeineLocalCache l1Cache;

    private final RedisDistributedCache l2Cache;

    private final ChunkContentHydrator hydrator;

    private final RetrievalCacheMetrics metrics;

    private final DocumentRepository documentRepository;

    private final RetrievalSettings retrievalSettings;

    /**
     * P22 实验指标（可缺失：未启用 A/B 框架、或既有单测用 8 参构造器）。
     * 用 setter 注入而不是改构造器签名，保证 P20 的 8 参构造器与其 12 个单测零改动。
     */
    private ExperimentMetrics experimentMetrics;

    /** P22 实验指标注入（可选）。 */
    @Autowired(required = false)
    public void setExperimentMetrics(ExperimentMetrics experimentMetrics) {
        this.experimentMetrics = experimentMetrics;
    }

    /**
     * 构造注入（由 RetrievalCacheConfiguration 装配）。
     *
     * @param properties         缓存配置（Nacos 热刷新）
     * @param keyGenerator       key 生成器
     * @param l1Cache            L1 本地缓存
     * @param l2Cache            L2 Redis 缓存
     * @param hydrator           命中正文水合器
     * @param metrics            Micrometer/进程内指标
     * @param documentRepository 文档仓库（visibleDocIds → kbId 反查）
     * @param retrievalSettings  检索参数快照（参与 key 指纹）
     */
    public RetrievalCacheDecorator(RetrievalCacheProperties properties,
                                   RetrievalCacheKeyGenerator keyGenerator,
                                   CaffeineLocalCache l1Cache,
                                   RedisDistributedCache l2Cache,
                                   ChunkContentHydrator hydrator,
                                   RetrievalCacheMetrics metrics,
                                   DocumentRepository documentRepository,
                                   RetrievalSettings retrievalSettings) {
        this.properties = properties;
        this.keyGenerator = keyGenerator;
        this.l1Cache = l1Cache;
        this.l2Cache = l2Cache;
        this.hydrator = hydrator;
        this.metrics = metrics;
        this.documentRepository = documentRepository;
        this.retrievalSettings = retrievalSettings;
    }

    /**
     * 带缓存的检索调用。
     *
     * @param query         用户问题
     * @param visibleDocIds 可见 doc_id 集合
     * @param loader        真实检索（HybridRetriever::retrieve）
     * @return 检索结果（缓存命中时为水合重建的 HybridChunk）
     */
    public List<HybridChunk> retrieve(String query, Set<Long> visibleDocIds, Supplier<List<HybridChunk>> loader) {
        // ---- 0) 总开关：直接穿透，零副作用（软回滚路径） ----
        if (!properties.isEnabled()) {
            CacheAccessSignal.mark(CacheAccessSignal.BYPASS);
            return loader.get();
        }
        if (visibleDocIds == null || visibleDocIds.isEmpty()) {
            CacheAccessSignal.mark(CacheAccessSignal.BYPASS);
            return loader.get();
        }
        // ---- 1) 跳过判定 ----
        String skipReason = skipReason(query);
        if (skipReason != null) {
            metrics.onSkip();
            CacheAccessSignal.mark(CacheAccessSignal.BYPASS);
            log.debug("[RetrievalCache] 跳过缓存 reason={} query={}", skipReason, query);
            return loader.get();
        }
        RetrievalParams params;
        try {
            params = retrievalSettings.current();
        } catch (Exception e) {
            params = null;
        }
        if (params != null && params.rerankEnabled() && !properties.isCacheReranked()) {
            metrics.onSkip();
            CacheAccessSignal.mark(CacheAccessSignal.BYPASS);
            log.debug("[RetrievalCache] 跳过缓存 reason=cache-reranked=false（重排开启）");
            return loader.get();
        }

        // ---- 2) key（空间段 + 参数指纹 + query 哈希 + 可见集哈希） ----
        String scope = resolveScope(visibleDocIds);
        String key = keyGenerator.generate(scope, query, visibleDocIds, params);
        long t0 = System.currentTimeMillis();

        // ---- 3) L1 ----
        if (properties.isL1Enabled()) {
            List<HybridChunk> hit = readAndHydrate(l1Cache.get(key));
            if (hit != null) {
                metrics.onL1Hit();
                CacheAccessSignal.mark(CacheAccessSignal.HIT_L1);
                experimentHit();
                log.info("[RetrievalCache] L1 命中 key={} 片数={} 耗时{}ms", key, hit.size(),
                        System.currentTimeMillis() - t0);
                return hit;
            }
        }

        // ---- 4) L2 ----
        if (properties.isL2Enabled()) {
            List<HybridChunk> hit = readAndHydrate(l2Cache.get(key));
            if (hit != null) {
                metrics.onL2Hit();
                CacheAccessSignal.mark(CacheAccessSignal.HIT_L2);
                experimentHit();
                if (properties.isL1Enabled()) {
                    List<RetrievalCacheEntry> entries = toEntries(hit);
                    l1Cache.put(key, RetrievalCacheCodec.encode(entries), scope, entries);
                }
                log.info("[RetrievalCache] L2 命中 key={} 片数={} 耗时{}ms", key, hit.size(),
                        System.currentTimeMillis() - t0);
                return hit;
            }
        }

        // ---- 5) 真实检索 ----
        metrics.onMiss();
        CacheAccessSignal.mark(CacheAccessSignal.MISS);
        experimentMiss();
        long missStart = System.currentTimeMillis();
        List<HybridChunk> result = loader.get();
        long retrieveMs = System.currentTimeMillis() - missStart;
        if (result == null || result.isEmpty()) {
            log.info("[RetrievalCache] 未命中并回源 query={} 结果空（不缓存） 检索{}ms", query, retrieveMs);
            return result == null ? List.of() : result;
        }
        if (result.size() > properties.effectiveMaxResultSize()) {
            metrics.onSkip();
            log.info("[RetrievalCache] 结果集{}片 > 阈值{}，不写缓存 query={}",
                    result.size(), properties.effectiveMaxResultSize(), query);
            return result;
        }
        List<RetrievalCacheEntry> entries = toEntries(result);
        String encoded = RetrievalCacheCodec.encode(entries);
        if (encoded == null) {
            return result;
        }
        boolean wrote = false;
        if (properties.isL1Enabled()) {
            l1Cache.put(key, encoded, scope, entries);
            wrote = true;
        }
        if (properties.isL2Enabled()) {
            l2Cache.put(key, encoded, scope, entries);
            wrote = true;
        }
        if (wrote) {
            metrics.onWrite();
        }
        log.info("[RetrievalCache] 未命中已回源{} key={} 片数={} 检索{}ms scope={}",
                wrote ? "并写缓存" : "（L1/L2 均已关闭，未写缓存）", key, entries.size(), retrieveMs, scope);
        return result;
    }

    /** P22：缓存命中按实验组计数（无实验/无指标时 no-op）。 */
    private void experimentHit() {
        if (experimentMetrics == null) {
            return;
        }
        try {
            experimentMetrics.onHit(ExperimentContext.current());
        } catch (Exception e) {
            log.debug("[RetrievalCache] 实验命中指标失败：{}", e.getMessage());
        }
    }

    /** P22：缓存未命中按实验组计数（无实验/无指标时 no-op）。 */
    private void experimentMiss() {
        if (experimentMetrics == null) {
            return;
        }
        try {
            experimentMetrics.onMiss(ExperimentContext.current());
        } catch (Exception e) {
            log.debug("[RetrievalCache] 实验未命中指标失败：{}", e.getMessage());
        }
    }

    /**
     * 文档级失效（门禁②：导入成功 / 覆盖上传 / 快照回滚 / 回收站 / 硬删）。
     *
     * @param scope 空间标识
     * @param docId 文档 ID
     * @return 失效 key 数（L1+L2 近似合计）
     */
    public int evictDoc(String scope, long docId) {
        int l1 = properties.isL1Enabled() ? l1Cache.invalidateDoc(scope, docId) : 0;
        int l2 = properties.isL2Enabled() ? l2Cache.invalidateDoc(scope, docId) : 0;
        metrics.onInvalidate(l1 + l2);
        log.info("[RetrievalCache] 文档级失效 scope={} docId={} L1={} L2={}", scope, docId, l1, l2);
        return l1 + l2;
    }

    /**
     * 空间级失效（门禁⑤：空间停用 / 配额变更 / 手动清空单空间）。
     *
     * @param scope 空间标识
     * @return 失效 key 数
     */
    public int evictScope(String scope) {
        int l1 = properties.isL1Enabled() ? l1Cache.invalidateScope(scope) : 0;
        int l2 = properties.isL2Enabled() ? l2Cache.invalidateScope(scope) : 0;
        // 前缀只覆盖 scope == kbId 的 key；多空间用户（visible 集跨多个 kb）的 key
        // 形如 multi-xxxx，需按「该空间的文档」做一轮文档级补充失效（全局 docId 倒排）。
        int docL1 = 0;
        int docL2 = 0;
        List<Long> docIds = properties.isL1Enabled() || properties.isL2Enabled()
                ? docIdsOfScope(scope) : List.of();
        for (Long docId : docIds) {
            if (properties.isL1Enabled()) {
                docL1 += l1Cache.invalidateDoc(scope, docId);
            }
            if (properties.isL2Enabled()) {
                docL2 += l2Cache.invalidateDoc(scope, docId);
            }
        }
        int total = l1 + l2 + docL1 + docL2;
        metrics.onInvalidate(total);
        log.info("[RetrievalCache] 空间级失效 scope={} L1={} L2={} 文档级补充 L1={} L2={}（空间文档 {} 篇）",
                scope, l1, l2, docL1, docL2, docIds.size());
        return total;
    }

    /**
     * 空间内未删除文档 ID（空间级失效的文档级补充路径）。
     *
     * @param kbId 空间
     * @return 文档 ID 列表（异常/空返回空列表）
     */
    private List<Long> docIdsOfScope(String kbId) {
        if (kbId == null || kbId.isBlank() || "unknown".equals(kbId)) {
            return List.of();
        }
        try {
            List<Long> ids = documentRepository.findDocIdsByKbIdAndDeletedAtIsNull(kbId);
            return ids == null ? List.of() : ids;
        } catch (Exception e) {
            log.warn("[RetrievalCache] 空间文档反查失败，仅按前缀失效 kbId={}: {}", kbId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 全局清空（门禁⑤）。
     *
     * @return 清空 key 数
     */
    public int clearAll() {
        int l1 = properties.isL1Enabled() ? l1Cache.clear() : 0;
        int l2 = properties.isL2Enabled() ? l2Cache.clearAll() : 0;
        metrics.onInvalidate(l1 + l2);
        log.info("[RetrievalCache] 全局清空 L1={} L2={}", l1, l2);
        return l1 + l2;
    }

    /**
     * 当前空间标识（管理接口/预热复用；供诊断展示）。
     *
     * @param visibleDocIds 可见集
     * @return 空间标识
     */
    public String resolveScope(Set<Long> visibleDocIds) {
        try {
            List<String> kbIds = documentRepository.findDistinctKbIdsByDocIdIn(visibleDocIds);
            return keyGenerator.scopeOf(null, kbIds);
        } catch (Exception e) {
            log.warn("[RetrievalCache] kbId 反查失败，空间段降级为 unknown: {}", e.getMessage());
            return "unknown";
        }
    }

    /**
     * 只读统计快照（/status 用）。
     *
     * @return 统计
     */
    public CacheStats stats() {
        return new CacheStats(
                properties.isEnabled(), properties.isL1Enabled(), properties.isL2Enabled(),
                properties.isCacheReranked(), properties.effectiveL1TtlSeconds(),
                properties.effectiveL2TtlSeconds(), properties.effectiveMaxResultSize(),
                properties.effectiveLongQueryMaxChars(), properties.effectiveKeyPrefix(),
                metrics.l1Hits(), metrics.l2Hits(), metrics.misses(), metrics.skipped(),
                metrics.writes(), metrics.invalidated(), metrics.hitRate(),
                l1Cache.size(), l1Cache.docIndexSize(),
                properties.isL2Enabled() ? l2Cache.keyCount() : 0L,
                l2Cache.failedCount(), l2Cache.lastError());
    }

    /** 跳过原因（null=可以缓存）。 */
    private String skipReason(String query) {
        if (query == null || query.isBlank()) {
            return "empty-query";
        }
        if (properties.blacklisted(query)) {
            return "blacklist-or-too-long";
        }
        return null;
    }

    /** 读取 + 解码 + 水合；任一环节不可用返回 null（按未命中）。 */
    private List<HybridChunk> readAndHydrate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<RetrievalCacheEntry> entries = RetrievalCacheCodec.decode(raw);
        if (entries.isEmpty()) {
            return null;
        }
        Map<String, ChunkContentHydrator.HydratedChunk> hydrated = hydrator.hydrate(entries);
        if (hydrated.isEmpty()) {
            return null;
        }
        List<HybridChunk> out = new ArrayList<>(entries.size());
        for (RetrievalCacheEntry e : entries) {
            ChunkContentHydrator.HydratedChunk h = hydrated.get(e.id());
            if (h == null) {
                return null;
            }
            out.add(new HybridChunk(e.docId(), e.chunkIndex(), h.title(), h.content(),
                    e.vectorScore(), e.bm25Score(), e.rrfScore(), e.source()));
        }
        return out;
    }

    /** HybridChunk → 缓存元数据（丢弃正文，硬约束 4）。 */
    private List<RetrievalCacheEntry> toEntries(List<HybridChunk> chunks) {
        List<RetrievalCacheEntry> out = new ArrayList<>(chunks.size());
        int rank = 0;
        for (HybridChunk c : chunks) {
            out.add(new RetrievalCacheEntry(c.docId(), c.chunkIndex(), c.title(),
                    c.vectorScore(), c.bm25Score(), c.rrfScore(), c.source(), rank++));
        }
        return out;
    }

    /**
     * 缓存统计快照（记录型，直接 JSON 序列化给管理接口）。
     *
     * @param enabled         总开关
     * @param l1Enabled       L1 开关
     * @param l2Enabled       L2 开关
     * @param cacheReranked   是否缓存重排结果
     * @param l1TtlSeconds    L1 TTL
     * @param l2TtlSeconds    L2 TTL
     * @param maxResultSize   结果集阈值
     * @param longQueryChars  长 query 阈值
     * @param keyPrefix       key 前缀
     * @param l1Hits          L1 命中数
     * @param l2Hits          L2 命中数
     * @param misses          未命中数
     * @param skipped         跳过数
     * @param writes          写入数
     * @param invalidations   失效事件数
     * @param hitRate         命中率
     * @param l1Size          L1 条目数
     * @param l1DocIndex      L1 文档倒排数
     * @param l2Keys          L2 key 数
     * @param l2Failures      L2 失败次数
     * @param l2LastError     L2 最近错误
     */
    public record CacheStats(boolean enabled, boolean l1Enabled, boolean l2Enabled,
                             boolean cacheReranked, int l1TtlSeconds, int l2TtlSeconds,
                             int maxResultSize, int longQueryChars, String keyPrefix,
                             long l1Hits, long l2Hits, long misses, long skipped,
                             long writes, long invalidations, double hitRate,
                             long l1Size, int l1DocIndex, long l2Keys,
                             long l2Failures, String l2LastError) {
    }

    /**
     * 供预热/诊断构造 entry 的便捷方法（不写入缓存）。
     *
     * @param chunks 片段
     * @return 元数据
     */
    public List<RetrievalCacheEntry> entriesOf(List<HybridChunk> chunks) {
        return chunks == null ? List.of() : toEntries(chunks);
    }

    /**
     * 便于调试：把元数据按 id 索引。
     *
     * @param entries 元数据
     * @return id → entry
     */
    public Map<String, RetrievalCacheEntry> indexById(List<RetrievalCacheEntry> entries) {
        Map<String, RetrievalCacheEntry> out = new LinkedHashMap<>();
        if (entries != null) {
            for (RetrievalCacheEntry e : entries) {
                out.put(e.id(), e);
            }
        }
        return out;
    }
}