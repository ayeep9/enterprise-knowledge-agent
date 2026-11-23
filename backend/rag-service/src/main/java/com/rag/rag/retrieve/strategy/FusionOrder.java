package com.rag.rag.retrieve.strategy;

import java.util.Comparator;

/**
 * ============================================================================
 * 融合结果统一排序器 FusionOrder（P21）
 * ----------------------------------------------------------------------------
 * 所有策略输出统一用「融合得分降序 + 分片 ID 升序」收敛：
 *   - 稳定排序：得分相同（RRF 常见并列）时按 docId:chunkIndex 字典序，
 *     保证同一 query 多次检索顺序完全一致（缓存/快照/单测可复现）；
 *   - 单一实现，避免各策略各写一份排序导致行为漂移。
 * ============================================================================
 */
final class FusionOrder {

    /** 统一排序规则：得分降序，同分按 id 升序。 */
    static final Comparator<FusedChunk> DESC = Comparator
            .comparingDouble(FusedChunk::fusedScore).reversed()
            .thenComparing(FusedChunk::id);

    private FusionOrder() {
    }
}
