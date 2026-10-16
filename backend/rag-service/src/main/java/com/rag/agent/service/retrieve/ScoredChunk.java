package com.rag.agent.service.retrieve;

/**
 * ============================================================================
 * 检索候选片段（retrieve 包内部统一载体）
 * ----------------------------------------------------------------------------
 * 向量路（Milvus RetrievedChunk）与 BM25 路（Bm25Index）召回的片段，
 * 统一规整为本记录后进入 RRF 融合。
 *
 * @param docId      文档 ID
 * @param chunkIndex 片段序号（同一文档内唯一）
 * @param title      文档标题
 * @param content    片段正文
 * @param score      该路原始相关性分（向量=COSINE，BM25=Okapi 分）
 */
public record ScoredChunk(long docId, int chunkIndex, String title, String content, double score) {
}
