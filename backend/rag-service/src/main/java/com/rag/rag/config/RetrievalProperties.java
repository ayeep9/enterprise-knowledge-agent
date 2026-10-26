package com.rag.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 混合检索参数配置（rag.retrieval.*，P2 新增；P8 扩展为全参数可热刷新）
 * ----------------------------------------------------------------------------
 * 职责：
 *   控制 HybridRetriever 的「向量召回 + BM25 召回 → 融合 → Reranker 重排」全链路参数。
 *
 * P8 参数结构（全部支持 Nacos 热刷新，详见 RetrievalParams / RetrievalSettings）：
 * <pre>
 * rag:
 *   retrieval:
 *     hybrid.enabled: true            # 总开关：false = 纯向量（回落 P7 基线）
 *     vector.top-k: 20                # 向量路召回条数
 *     bm25.top-k: 20                  # BM25 路召回条数
 *     fusion.strategy: rrf            # rrf | weighted
 *     fusion.alpha: 0.5               # 加权融合向量权重
 *     fusion.beta: 0.5                # 加权融合 BM25 权重
 *     rrf-k: 60                       # RRF 常数
 *     rerank.enabled: true            # 重排开关
 *     rerank.top-n: 5                 # 进入 prompt 的片段数
 *     rerank.model: bge-m3            # bge-m3 | demo | llm
 *     rerank.max-candidates: 20       # 送入重排的候选上限
 *     rerank.breaker-threshold: 3     # 连续失败 N 次熔断
 *     rerank.breaker-cooldown-seconds: 30
 *     fallback.vector-only: true      # 混合链路异常时回落纯向量
 *     reranker: demo                  # 兼容旧字段（仅当 rerank.model 找不到实现时使用）
 *     tokenizer: jieba                # jieba | hanlp
 * </pre>
 *
 * 演示代码（Demo）：
 *   - BM25 为内存级倒排索引（jieba 分词，文档/片段粒度），重启即失；
 * 生产推荐写法（Prod）：
 *   - BM25 侧替换为 Elasticsearch / OpenSearch（分布式倒排 + 持久化 + 分片），
 *   - Reranker 切换为交叉编码器 API（如 bge-reranker-v2-m3 / Cohere Rerank）。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.retrieval")
public class RetrievalProperties {

    /** 向量召回 topK（兼容旧字段；P8 起以 vector.top-k 为准） */
    private int vectorTopK = 8;

    /** BM25 召回 topK（兼容旧字段；P8 起以 bm25.top-k 为准） */
    private int bm25TopK = 8;

    /** RRF 融合常数 k（标准 RRF 论文取值 60，勿随意改） */
    private int rrfK = 60;

    /** 重排后最终返回片段数（兼容旧字段；P8 起以 rerank.top-n 为准） */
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

    /** 混合检索总开关（rag.retrieval.hybrid.*） */
    private Hybrid hybrid = new Hybrid();

    /** 向量召回参数（rag.retrieval.vector.*） */
    private Vector vector = new Vector();

    /** BM25 召回参数（rag.retrieval.bm25.*） */
    private Bm25 bm25 = new Bm25();

    /** 融合参数（rag.retrieval.fusion.*） */
    private Fusion fusion = new Fusion();

    /** 重排参数（rag.retrieval.rerank.*） */
    private Rerank rerank = new Rerank();

    /** 降级参数（rag.retrieval.fallback.*） */
    private Fallback fallback = new Fallback();

    /** 混合检索总开关。 */
    @Data
    public static class Hybrid {

        /** true=向量+BM25 混合；false=纯向量（回落 P7 基线） */
        private boolean enabled = true;
    }

    /** 向量召回参数。 */
    @Data
    public static class Vector {

        /** 向量路召回条数（Milvus ANN topK） */
        private int topK = 20;
    }

    /** BM25 召回参数。 */
    @Data
    public static class Bm25 {

        /** BM25 路召回条数 */
        private int topK = 20;
    }

    /** 融合参数。 */
    @Data
    public static class Fusion {

        /** 融合策略：rrf | weighted */
        private String strategy = "rrf";

        /** 加权融合时向量分权重（仅 weighted 生效） */
        private double alpha = 0.5;

        /** 加权融合时 BM25 分权重（仅 weighted 生效） */
        private double beta = 0.5;
    }

    /** 重排参数。 */
    @Data
    public static class Rerank {

        /** 重排开关：false=融合结果直接截断返回 */
        private boolean enabled = true;

        /** 重排后进入 prompt 的片段数 */
        private int topN = 5;

        /** 重排实现：bge-m3（BGE-M3 embedding 余弦语义重排，默认）| demo | llm */
        private String model = "bge-m3";

        /** 送入重排的候选上限（控制 embedding 调用量/延迟） */
        private int maxCandidates = 20;

        /** 熔断阈值：连续失败次数达到即打开熔断 */
        private int breakerThreshold = 3;

        /** 熔断冷却秒数：冷却期内跳过重排，直接返回融合排序 */
        private int breakerCooldownSeconds = 30;
    }

    /** 降级参数。 */
    @Data
    public static class Fallback {

        /** 混合链路异常时是否自动回落纯向量（默认 true，绝不让问答因检索优化而失败） */
        private boolean vectorOnly = true;
    }
}
