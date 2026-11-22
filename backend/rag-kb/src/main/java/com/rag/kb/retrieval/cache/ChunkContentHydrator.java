package com.rag.kb.retrieval.cache;

import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.vector.MilvusVectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 缓存命中水合器 ChunkContentHydrator（P20）
 * ----------------------------------------------------------------------------
 * 硬约束 4：缓存只存「分片定位 + 分数」，正文永远从真实分片存储读取。
 * 水合顺序：
 *   1. {@link Bm25Index#chunkOf(long, int)}：内存索引同时持有 title/content，
 *      正常情况下一次遍历即可全部命中，零网络开销；
 *   2. 仍有缺失（BM25 持久化关闭后重启 / 索引未覆盖）→
 *      {@link MilvusVectorStore#queryChunksByDocIds(java.util.Collection)} 批量反查；
 *   3. 仍不完整 → 判定水合失败，由装饰器按「未命中」回退真实检索
 *      （不返回残缺结果，避免用户看到少了片段的答案）。
 * ============================================================================
 */
@Slf4j
@Component
public class ChunkContentHydrator {

    private final Bm25Index bm25Index;

    private final MilvusVectorStore vectorStore;

    /**
     * 构造注入。
     *
     * @param bm25Index   BM25 内存索引（正文第一来源）
     * @param vectorStore Milvus 向量存储（正文兜底来源）
     */
    public ChunkContentHydrator(Bm25Index bm25Index, MilvusVectorStore vectorStore) {
        this.bm25Index = bm25Index;
        this.vectorStore = vectorStore;
    }

    /**
     * 批量水合。
     *
     * @param entries 缓存元数据
     * @return id(docId:chunkIndex) → 水合结果；任一片缺失则返回空 Map（视为未命中）
     */
    public Map<String, HydratedChunk> hydrate(List<RetrievalCacheEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return Map.of();
        }
        Map<String, HydratedChunk> out = new LinkedHashMap<>(entries.size() * 2);
        Set<Long> missingDocIds = new LinkedHashSet<>();
        List<RetrievalCacheEntry> missing = new ArrayList<>();
        for (RetrievalCacheEntry e : entries) {
            MilvusVectorStore.ChunkRow row = safeChunkOf(e.docId(), e.chunkIndex());
            if (row != null) {
                out.put(e.id(), new HydratedChunk(e.docId(), e.chunkIndex(),
                        row.title() == null ? e.title() : row.title(), row.content()));
            } else {
                missing.add(e);
                missingDocIds.add(e.docId());
            }
        }
        if (!missing.isEmpty()) {
            Map<String, MilvusVectorStore.ChunkRow> fetched = safeQueryByDocIds(missingDocIds);
            for (RetrievalCacheEntry e : missing) {
                MilvusVectorStore.ChunkRow row = fetched.get(e.id());
                if (row != null) {
                    out.put(e.id(), new HydratedChunk(e.docId(), e.chunkIndex(),
                            row.title() == null ? e.title() : row.title(), row.content()));
                }
            }
        }
        if (out.size() < entries.size()) {
            log.warn("[RetrievalCache] 水合不完整 期望{}片 实得{}片（按未命中回退真实检索）",
                    entries.size(), out.size());
            return Map.of();
        }
        return out;
    }

    /** BM25 取片（异常降级为缺失）。 */
    private MilvusVectorStore.ChunkRow safeChunkOf(long docId, int chunkIndex) {
        try {
            return bm25Index.chunkOf(docId, chunkIndex);
        } catch (Exception e) {
            log.debug("[RetrievalCache] BM25 取片异常 docId={} idx={}: {}", docId, chunkIndex, e.getMessage());
            return null;
        }
    }

    /** Milvus 批量反查（异常降级为空）。 */
    private Map<String, MilvusVectorStore.ChunkRow> safeQueryByDocIds(Set<Long> docIds) {
        try {
            Map<String, MilvusVectorStore.ChunkRow> out = new LinkedHashMap<>();
            for (MilvusVectorStore.ChunkRow row : vectorStore.queryChunksByDocIds(docIds)) {
                out.put(row.docId() + ":" + row.chunkIndex(), row);
            }
            return out;
        } catch (Exception e) {
            log.warn("[RetrievalCache] Milvus 水合反查失败（按未命中处理）: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * 水合结果。
     *
     * @param docId      文档 ID
     * @param chunkIndex 片段序号
     * @param title      标题（缓存元信息或真实标题）
     * @param content    正文（真实分片存储读取）
     */
    public record HydratedChunk(long docId, int chunkIndex, String title, String content) {
    }
}
