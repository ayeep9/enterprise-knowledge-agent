package com.rag.agent.service.retrieve;

import java.util.List;

/**
 * ============================================================================
 * Reranker 重排器接口（契约 §4：接口 + 多实现，按 rag.retrieval.reranker 切换）
 * ----------------------------------------------------------------------------
 * 职责：对 RRF 融合后的候选片段做精排，输出最终进入 LLM prompt 的上下文。
 * 实现扩展点：
 *   - demo：OverlapReranker（jieba 词重叠 + 位置打分，零成本演示）；
 *   - llm：LlmReranker（LLM 打分，默认关闭）。
 * 生产推荐写法（Prod）：交叉编码器（bge-reranker-v2-m3 / Cohere Rerank API），
 *   精排延迟控制在百毫秒级，并对 topN 结果做去重与相邻合并。
 */
public interface Reranker {

    /**
     * 重排候选片段。
     *
     * @param query     用户问题
     * @param candidates RRF 融合后的候选（按 rrfScore 降序传入）
     * @return 重排后的片段列表（实现内决定截断策略；调用方再按 rerankTopN 截取）
     */
    List<HybridChunk> rerank(String query, List<HybridChunk> candidates);

    /**
     * 实现名（与配置 rag.retrieval.reranker 对应：demo / llm）。
     *
     * @return 实现标识
     */
    String name();
}
