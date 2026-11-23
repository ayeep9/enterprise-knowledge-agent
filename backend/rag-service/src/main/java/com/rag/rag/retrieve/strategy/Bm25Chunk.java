package com.rag.rag.retrieve.strategy;

/**
 * ============================================================================
 * BM25 路召回分片 Bm25Chunk（P21 SPI 输入模型）
 * ----------------------------------------------------------------------------
 * 与 {@link VectorChunk} 对称：仅携带原始 BM25 得分，供策略做归一化/加权，
 * 不含正文。
 * ============================================================================
 *
 * @param docId      文档 ID
 * @param chunkIndex 分片序号
 * @param score      BM25 原始得分（无上界，不同 query 之间不可直接比较）
 */
public record Bm25Chunk(long docId, int chunkIndex, double score) {

    /** 分片唯一键（docId:chunkIndex）。 */
    public String id() {
        return docId + ":" + chunkIndex;
    }
}
