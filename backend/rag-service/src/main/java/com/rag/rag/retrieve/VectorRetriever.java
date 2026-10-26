package com.rag.rag.retrieve;

import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.vector.MilvusVectorStore;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * 向量召回通道 VectorRetriever（P8 新增）
 * ----------------------------------------------------------------------------
 * 链路：query → EmbeddingClient（bge-m3，1024 维）→ Milvus ANN topK（权限 filter 下推）。
 *
 * 行为保持 P7 基线：仅仅把 HybridRetriever 内联的向量路抽成可插拔通道，
 * 不改动 ChunkStrategy/向量化/入库等业务代码。
 *
 * 演示代码（Demo）：单条同步 embedding；生产推荐写法（Prod）：查询向量按
 *   query normalized hash 缓存（契约 §6 recall:cache:*），并对 ANN 结果做
 *   score 阈值截断（低于阈值不进入融合，抑制噪声）。
 * ============================================================================
 */
@Slf4j
@Component
public class VectorRetriever implements RetrievalChannel {

    /** Embedding 客户端（bge-m3） */
    private final EmbeddingClient embeddingClient;

    /** Milvus 向量存储 */
    private final MilvusVectorStore vectorStore;

    /**
     * Spring 构造注入。
     *
     * @param embeddingClient Embedding 客户端
     * @param vectorStore     Milvus 存储
     */
    public VectorRetriever(EmbeddingClient embeddingClient, MilvusVectorStore vectorStore) {
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
    }

    /** {@inheritDoc} */
    @Override
    public String name() {
        return "vector";
    }

    /** {@inheritDoc} */
    @Override
    public List<ScoredChunk> recall(String query, Set<Long> visibleDocIds, int topK) throws Exception {
        List<Float> vec = embeddingClient.embedOne(query);
        String filter = PermissionFilter.buildFilterExpression(visibleDocIds);
        List<MilvusVectorStore.RetrievedChunk> hits = vectorStore.search(vec, topK, filter);
        log.debug("[VectorRetriever] query={} topK={} 命中{}片", query, topK, hits.size());
        return hits.stream()
                .map(h -> new ScoredChunk(h.docId(), h.chunkIndex(), h.title(), h.content(), h.score()))
                .toList();
    }
}
