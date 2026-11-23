package com.rag.kb.evaluation.sample;

/**
 * ============================================================================
 * 采样载荷 RetrievalSamplePayload（P23）
 * ----------------------------------------------------------------------------
 * 在线程内构建完成后入队，异步落库；所有字段都是不可变值，避免跨线程共享可变状态。
 *
 * @param kbId         知识库空间（单空间才采样，多空间跳过）
 * @param expId        实验 ID（基线 baseline）
 * @param version      实验版本（基线 baseline）
 * @param query        用户问句（已截断）
 * @param strategySig  融合策略签名（P21）
 * @param experimentSig 实验签名（P22，基线 null）
 * @param cacheStatus  HIT_L1 / HIT_L2 / MISS / BYPASS
 * @param traceId      链路 ID
 * @param latencyMs    检索耗时（含缓存层）
 * @param hitCount     最终命中片数
 * @param recallJson   原始召回（向量/BM25 命中分片）
 * @param fusedJson    融合结果（topN 元信息 + 正文）
 * @param sampledAt    采样时间戳（毫秒）
 */
public record RetrievalSamplePayload(
        String kbId,
        String expId,
        String version,
        String query,
        String strategySig,
        String experimentSig,
        String cacheStatus,
        String traceId,
        int latencyMs,
        int hitCount,
        String recallJson,
        String fusedJson,
        long sampledAt) {
}
