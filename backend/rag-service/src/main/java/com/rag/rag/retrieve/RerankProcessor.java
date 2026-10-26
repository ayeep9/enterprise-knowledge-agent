package com.rag.rag.retrieve;

import java.util.List;

/**
 * ============================================================================
 * 重排器接口 RerankProcessor（P8 新增，策略模式扩展点）
 * ----------------------------------------------------------------------------
 * 实现对融合后的候选做精排。当前实现：
 *   - bge-m3：调用 Ollama 的 bge-m3 embedding 接口，用「查询向量 × 片段向量」余弦
 *     相似度打分重排（复用 rag.embedding.base-url，不新增外部服务）；
 *   - demo：jieba 词重叠（原有 OverlapReranker，经适配器接入）；
 *   - llm：LLM 打分（原有 LlmReranker，默认关闭）。
 *
 * 契约：允许抛异常——编排器负责「熔断 + 降级」，重排失败绝不能阻断问答。
 * ============================================================================
 */
public interface RerankProcessor {

    /**
     * 实现名（与 rag.retrieval.rerank.model 对应）。
     *
     * @return bge-m3 | demo | llm
     */
    String name();

    /**
     * 精排候选片段。
     *
     * @param query      用户问题
     * @param candidates 融合后候选（按融合分降序）
     * @return 重排后的列表（不负责最终 topN 截断，由编排器统一截取）
     * @throws Exception 重排服务不可用/打分失败
     */
    List<HybridChunk> rerank(String query, List<HybridChunk> candidates) throws Exception;
}
