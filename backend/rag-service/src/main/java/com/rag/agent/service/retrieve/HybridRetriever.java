package com.rag.agent.service.retrieve;

import com.rag.agent.config.RetrievalProperties;
import com.rag.agent.service.embedding.EmbeddingClient;
import com.rag.agent.service.vector.MilvusVectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 混合检索编排器 HybridRetriever（P2 核心）
 * ----------------------------------------------------------------------------
 * 链路（契约 §4：retrieve 包）：
 *   用户问题
 *     → 向量路：Embedding → Milvus ANN topK（权限 filter 下推）
 *     → 关键词路：BM25 内存倒排 topK（权限集合内存过滤）
 *     → RRF 融合（k=60）合并去重
 *     → Reranker 精排（demo|llm 可配）
 *     → 截断 rerankTopN 返回。
 *
 * 演示代码（Demo）：向量路异常时降级为纯 BM25（不阻断问答）；
 * 生产推荐写法（Prod）：双路都要写入 MetricsService 命中率监控，
 *   召回为空时触发 badcase 上报（P3 obs/eval 闭环）。
 */
@Slf4j
@Component
public class HybridRetriever {

    /** Embedding 客户端 */
    private final EmbeddingClient embeddingClient;

    /** Milvus 向量存储 */
    private final MilvusVectorStore vectorStore;

    /** BM25 索引 */
    private final Bm25Index bm25Index;

    /** 检索参数 */
    private final RetrievalProperties props;

    /** 全部 Reranker 实现（按配置名挑选） */
    private final List<Reranker> rerankers;

    /**
     * Spring 构造注入。
     *
     * @param embeddingClient Embedding 客户端
     * @param vectorStore     Milvus 存储
     * @param bm25Index       BM25 索引
     * @param props           检索参数
     * @param rerankers       Reranker 实现集合
     */
    public HybridRetriever(EmbeddingClient embeddingClient,
                           MilvusVectorStore vectorStore,
                           Bm25Index bm25Index,
                           RetrievalProperties props,
                           List<Reranker> rerankers) {
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
        this.bm25Index = bm25Index;
        this.props = props;
        this.rerankers = rerankers;
    }

    /**
     * 混合检索主入口。
     *
     * @param query         用户问题（或 QueryAnalyzer 改写后的查询）
     * @param visibleDocIds 当前用户可见 doc_id 集合
     * @return 精排后片段（按相关性降序，长度 ≤ rerankTopN）
     */
    public List<HybridChunk> retrieve(String query, Set<Long> visibleDocIds) {
        if (!PermissionFilter.hasAnyVisibleDoc(visibleDocIds)) {
            return List.of();
        }
        String filter = PermissionFilter.buildFilterExpression(visibleDocIds);

        // ===== 路 1：向量召回（异常降级，不阻断 BM25 路） =====
        Map<String, HybridChunk> byId = new LinkedHashMap<>();
        List<String> vecIds = new ArrayList<>();
        try {
            List<Float> vec = embeddingClient.embedOne(query);
            List<MilvusVectorStore.RetrievedChunk> vhits =
                    vectorStore.search(vec, props.getVectorTopK(), filter);
            for (MilvusVectorStore.RetrievedChunk h : vhits) {
                String id = h.docId() + ":" + h.chunkIndex();
                vecIds.add(id);
                byId.put(id, new HybridChunk(h.docId(), h.chunkIndex(), h.title(), h.content(),
                        h.score(), 0.0, 0.0, "vector"));
            }
        } catch (Exception e) {
            // 演示代码：向量路挂了降级关键词路；生产应打降级告警指标
            log.warn("[HybridRetriever] 向量检索失败降级为 BM25 单路: {}", e.getMessage());
        }

        // ===== 路 2：BM25 关键词召回 =====
        List<String> bm25Ids = new ArrayList<>();
        List<ScoredChunk> bhits = bm25Index.search(query, visibleDocIds, props.getBm25TopK());
        for (ScoredChunk h : bhits) {
            String id = h.docId() + ":" + h.chunkIndex();
            bm25Ids.add(id);
            // 两路同时命中的片段合并为 source=both
            byId.merge(id,
                    new HybridChunk(h.docId(), h.chunkIndex(), h.title(), h.content(),
                            0.0, h.score(), 0.0, "bm25"),
                    (oldN, newN) -> new HybridChunk(oldN.docId(), oldN.chunkIndex(), oldN.title(),
                            oldN.content(), oldN.vectorScore(), newN.bm25Score(), 0.0, "both"));
        }

        if (byId.isEmpty()) {
            return List.of();
        }

        // ===== RRF 融合（标准 k=60） =====
        Map<String, Double> rrf = RrfFusion.fuse(List.of(vecIds, bm25Ids), props.getRrfK());
        List<HybridChunk> fused = new ArrayList<>();
        for (Map.Entry<String, Double> e : rrf.entrySet()) {
            HybridChunk c = byId.get(e.getKey());
            if (c != null) {
                fused.add(new HybridChunk(c.docId(), c.chunkIndex(), c.title(), c.content(),
                        c.vectorScore(), c.bm25Score(), e.getValue(), c.source()));
            }
        }
        fused.sort(Comparator.comparingDouble(HybridChunk::rrfScore).reversed());

        // ===== Reranker 精排（按配置选择 demo / llm） =====
        Reranker reranker = rerankers.stream()
                .filter(r -> r.name().equalsIgnoreCase(props.getReranker()))
                .findFirst()
                .orElse(rerankers.isEmpty() ? null : rerankers.get(0));
        if (reranker == null) {
            return fused;
        }
        List<HybridChunk> reranked;
        try {
            reranked = reranker.rerank(query, fused);
        } catch (Exception e) {
            // P2 项6：LLM 精排失败时回退 demo（jieba 词重叠），不阻断问答主链路。
            // 生产推荐写法（Prod）：用交叉编码器替代生成式 LLM，并对精排失败打降级指标告警。
            log.warn("[HybridRetriever] reranker={} 精排异常，回退 demo 词重叠策略: {}",
                    reranker.name(), e.getMessage());
            Reranker fallback = rerankers.stream()
                    .filter(r -> "demo".equalsIgnoreCase(r.name()))
                    .findFirst().orElse(null);
            reranked = fallback != null ? fallback.rerank(query, fused) : fused;
        }
        log.info("[HybridRetriever] query={} 向量{}片 BM25{}片 融合{}片 精排返回{}片",
                query, vecIds.size(), bm25Ids.size(), fused.size(),
                Math.min(reranked.size(), props.getRerankTopN()));
        return reranked.size() > props.getRerankTopN()
                ? new ArrayList<>(reranked.subList(0, props.getRerankTopN()))
                : reranked;
    }
}
