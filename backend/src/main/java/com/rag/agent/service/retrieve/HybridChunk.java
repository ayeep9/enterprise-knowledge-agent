package com.rag.agent.service.retrieve;

/**
 * ============================================================================
 * 融合后候选片段（HybridRetriever 内部载体）
 * ----------------------------------------------------------------------------
 * 同时携带两路原始分与 RRF 融合分，便于日志/调试溯源；
 * source 标注该片段由哪一路召回（vector/bm25/both）。
 *
 * @param docId      文档 ID
 * @param chunkIndex 片段序号
 * @param title      文档标题
 * @param content    片段正文
 * @param vectorScore 向量路原始分（未命中为 0）
 * @param bm25Score   BM25 路原始分（未命中为 0）
 * @param rrfScore    RRF 融合总分
 * @param source      召回来源标注
 */
public record HybridChunk(long docId, int chunkIndex, String title, String content,
                          double vectorScore, double bm25Score, double rrfScore, String source) {

    /**
     * 片段唯一标识（RRF 融合去重键）。
     *
     * @return docId:chunkIndex
     */
    public String id() {
        return docId + ":" + chunkIndex;
    }
}
