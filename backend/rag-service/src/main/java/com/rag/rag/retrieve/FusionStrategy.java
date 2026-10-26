package com.rag.rag.retrieve;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 融合策略接口 FusionStrategy（P8 新增，策略模式扩展点）
 * ----------------------------------------------------------------------------
 * 输入两路候选（id 排序列表 + id→片段池），输出融合并降序的候选。
 * 实现：
 *   - rrf：倒数排名融合（默认，量纲无关，稳健）；
 *   - weighted：加权分数融合（alpha*向量 + beta*BM25，各自 min-max 归一后加权）。
 *
 * 契约：不抛异常、不改动入参；空输入返回空列表。
 * ============================================================================
 */
public interface FusionStrategy {

    /**
     * 策略名（与 rag.retrieval.fusion.strategy 对应）。
     *
     * @return rrf | weighted
     */
    String name();

    /**
     * 执行融合。
     *
     * @param pool       id → 片段（含两路原始分），至少一路命中
     * @param vectorIds  向量路 id 列表（按向量分降序）
     * @param bm25Ids    BM25 路 id 列表（按 BM25 分降序）
     * @param params     生效参数（rrfK / alpha / beta）
     * @return 按融合分降序的候选
     */
    List<HybridChunk> fuse(Map<String, HybridChunk> pool, List<String> vectorIds, List<String> bm25Ids,
                           RetrievalParams params);
}
