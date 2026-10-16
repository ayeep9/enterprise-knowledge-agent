package com.rag.agent.service.retrieve;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * RRF（Reciprocal Rank Fusion）多路融合器
 * ----------------------------------------------------------------------------
 * 标准公式：score(d) = Σ_{路} 1 / (k + rank_i(d))，rank 从 0 开始。
 * 论文 Rieke et al. 2021 推荐 k=60，对各路分数量纲不敏感，
 * 非常适合「向量 COSINE 分 + BM25 分」量纲不一致的融合场景。
 *
 * 演示代码（Demo）：纯内存静态计算，无状态、无依赖，可直接单测；
 * 生产推荐写法（Prod）：融合结果按 query hash 缓存（契约 §6 recall:cache:*），
 *   并对命中两路的片段给予额外加权（source=both 提权）。
 */
public final class RrfFusion {

    /** RRF 默认常数 k（论文标准值） */
    public static final int DEFAULT_K = 60;

    /** 工具类禁止实例化 */
    private RrfFusion() {
    }

    /**
     * 融合多路排序列表。
     *
     * @param rankedIdLists 每路候选 id 列表，已按该路相关性从高到低排序
     * @param k             RRF 常数（推荐 60）
     * @return id → RRF 融合总分（仅出现在至少一路中的 id）
     */
    public static Map<String, Double> fuse(List<List<String>> rankedIdLists, int k) {
        Map<String, Double> scores = new HashMap<>();
        if (rankedIdLists == null) {
            return scores;
        }
        for (List<String> ranked : rankedIdLists) {
            if (ranked == null) {
                continue;
            }
            for (int i = 0; i < ranked.size(); i++) {
                String id = ranked.get(i);
                // 核心公式：1 / (k + rank)，rank 从 0 起故分母为 k + i + 1
                scores.merge(id, 1.0 / (k + i + 1), Double::sum);
            }
        }
        return scores;
    }
}
