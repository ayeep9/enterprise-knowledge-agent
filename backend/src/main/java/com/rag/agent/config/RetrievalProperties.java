package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 混合检索参数配置（rag.retrieval.*，P2 新增）
 * ----------------------------------------------------------------------------
 * 职责：
 *   控制 HybridRetriever 的「向量召回 + BM25 召回 → RRF 融合 → Reranker 重排」
 *   全链路参数。
 *
 * 演示代码（Demo）：
 *   - BM25 为内存级倒排索引（jieba 分词，文档/片段粒度），重启即失；
 * 生产推荐写法（Prod）：
 *   - BM25 侧替换为 Elasticsearch / OpenSearch（分布式倒排 + 持久化 + 分片），
 *   - Reranker 切换为交叉编码器 API（如 bge-reranker-v2-m3 / Cohere Rerank）。
 */
@Data
@ConfigurationProperties(prefix = "rag.retrieval")
public class RetrievalProperties {

    /** 向量召回 topK（Milvus ANN） */
    private int vectorTopK = 8;

    /** BM25 召回 topK（内存倒排） */
    private int bm25TopK = 8;

    /** RRF 融合常数 k（标准 RRF 论文取值 60，勿随意改） */
    private int rrfK = 60;

    /** 重排后最终返回片段数（进入 prompt 的上下文条数） */
    private int rerankTopN = 5;

    /** Reranker 选择：demo=jieba 词重叠演示实现；llm=LLM 打分重排（默认关闭） */
    private String reranker = "demo";

    /**
     * P3 项8：BM25/Reranker 使用的中文分词器选择。
     * jieba = com.huaban:jieba-analysis:1.0.2（默认，保持既有召回行为）；
     * hanlp = com.hankcs:hanlp:portable-1.8.6（Apache-2.0，2024-12 仍在更新）。
     * 注意：切换分词器后须重建 BM25 索引（重启 + 重传文档），否则召回口径不一致。
     */
    private String tokenizer = "jieba";
}
