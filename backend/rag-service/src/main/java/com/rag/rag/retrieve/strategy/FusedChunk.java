package com.rag.rag.retrieve.strategy;

/**
 * ============================================================================
 * 融合后分片 FusedChunk（P21 SPI 输出模型）
 * ----------------------------------------------------------------------------
 * 策略只负责「算分 + 排序」，正文由 {@code HybridRetriever} 按 (docId, chunkIndex)
 * 从原池回填，从而保证策略可插拔且不接触用户可见内容。
 * ============================================================================
 *
 * @param docId       文档 ID
 * @param chunkIndex  分片序号
 * @param fusedScore  融合后得分（越大越靠前；rrf 策略下为 Σ1/(k+rank)）
 * @param vectorScore 向量原始得分（未命中向量路为 0）
 * @param bm25Score   BM25 原始得分（未命中 BM25 路为 0）
 * @param source      命中来源标记：vector | bm25 | both（与既有 HybridChunk 语义对齐）
 */
public record FusedChunk(long docId, int chunkIndex, double fusedScore,
                         double vectorScore, double bm25Score, String source) {

    /** 分片唯一键。 */
    public String id() {
        return docId + ":" + chunkIndex;
    }
}
