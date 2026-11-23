package com.rag.rag.retrieve.strategy;

/**
 * ============================================================================
 * 向量路召回分片 VectorChunk（P21 SPI 输入模型）
 * ----------------------------------------------------------------------------
 * 由 {@code HybridRetriever} 从既有 {@code HybridChunk} 池投影而来，只携带融合排序
 * 需要的三元组（文档 ID / 分片序号 / 原始得分），不含正文：
 * 策略实现不应读取/修改正文，避免把排序逻辑与内容水合耦合。
 * ============================================================================
 *
 * @param docId      文档 ID
 * @param chunkIndex 分片序号（同一文档内从 0 开始）
 * @param score      向量相似度原始得分（COSINE，越大越相关）
 */
public record VectorChunk(long docId, int chunkIndex, double score) {

    /** 分片唯一键（与 HybridChunk.id() 契约一致：docId:chunkIndex）。 */
    public String id() {
        return docId + ":" + chunkIndex;
    }
}
