package com.rag.rag.retrieve;

import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * 召回通道接口 RetrievalChannel（P8 新增，策略模式扩展点）
 * ----------------------------------------------------------------------------
 * 一路召回 = 一个实现：当前有向量路（VectorRetriever）与关键词路（Bm25Retriever），
 * 未来可插拔 ES / 图检索 / 多路向量模型，只需新增实现类，HybridRetriever 编排不变。
 *
 * 契约：
 *   - 只负责「召回 + 本路打分」，不做融合、不做重排；
 *   - 允许抛异常（由编排器做单路降级，不阻断另一路）；
 *   - 返回列表须按本路相关性降序（融合策略依赖顺序计算 rank）。
 * ============================================================================
 */
public interface RetrievalChannel {

    /**
     * 通道名（日志/观测用）。
     *
     * @return vector | bm25
     */
    String name();

    /**
     * 执行召回。
     *
     * @param query         查询语句
     * @param visibleDocIds 当前用户可见 doc_id 集合（权限过滤）
     * @param topK          本路召回条数
     * @return 按本路分数降序的候选片段
     * @throws Exception 通道不可用（调用方捕获并降级）
     */
    List<ScoredChunk> recall(String query, Set<Long> visibleDocIds, int topK) throws Exception;
}
