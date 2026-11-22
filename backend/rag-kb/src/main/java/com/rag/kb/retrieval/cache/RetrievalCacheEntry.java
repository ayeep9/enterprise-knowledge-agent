package com.rag.kb.retrieval.cache;

/**
 * ============================================================================
 * 缓存分片元数据 RetrievalCacheEntry（P20）
 * ----------------------------------------------------------------------------
 * 硬约束 4：缓存不落地大文本 —— 只持久化「分片定位 + 三路分数 + 排序信息」，
 * 正文（content）一律不写入 L1/L2，命中后由 {@link ChunkContentHydrator}
 * 从 BM25 内存索引 / Milvus 分片存储重新读取。
 *
 * @param docId       文档 ID
 * @param chunkIndex  片段序号
 * @param title       文档标题（短元信息，便于命中后直接组装展示）
 * @param vectorScore 向量路原始分
 * @param bm25Score   BM25 路原始分
 * @param rrfScore    RRF 融合分
 * @param source      召回来源标注（vector/bm25/both）
 * @param rank        在结果列表中的位次（0 起，保序）
 * ============================================================================
 */
public record RetrievalCacheEntry(long docId,
                                  int chunkIndex,
                                  String title,
                                  double vectorScore,
                                  double bm25Score,
                                  double rrfScore,
                                  String source,
                                  int rank) {

    /**
     * 分片唯一标识。
     *
     * @return docId:chunkIndex
     */
    public String id() {
        return docId + ":" + chunkIndex;
    }
}
