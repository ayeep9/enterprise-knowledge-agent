package com.rag.kb.index;

import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.vector.MilvusVectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 双索引原子清理器 DualIndexCleaner（P18）
 * ----------------------------------------------------------------------------
 * 硬删链路要求「Milvus 向量分片 + BM25 倒排」成对清理：
 *   - 两个索引都必须尝试删除，任一异常都不静默放过；
 *   - 返回结构化结果，由上层决定是否标记 CLEAN_FAILED 并登记重试；
 *   - 本类不修改文档状态、不发布审计，保持单一职责（便于 Stub 单测）。
 * ============================================================================
 */
@Slf4j
@Component
public class DualIndexCleaner {

    private final MilvusVectorStore vectorStore;
    private final Bm25Index bm25Index;

    public DualIndexCleaner(MilvusVectorStore vectorStore, Bm25Index bm25Index) {
        this.vectorStore = vectorStore;
        this.bm25Index = bm25Index;
    }

    /**
     * 成对清理某文档的全部索引数据。
     *
     * @param docId 文档 ID
     * @return 两路清理结果（vectorOk/bm25Ok 全 true 才算成功）
     */
    public CleanResult clean(long docId) {
        boolean vectorOk = true;
        boolean bm25Ok = true;
        String error = null;

        try {
            vectorStore.deleteByDocId(docId);
            log.info("[DualIndexCleaner] Milvus 向量清理成功 docId={}", docId);
        } catch (Throwable e) {
            vectorOk = false;
            error = "Milvus 清理失败: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            log.warn("[DualIndexCleaner] Milvus 向量清理失败 docId={} err={}", docId, e.toString());
        }

        try {
            bm25Index.removeByDocId(docId);
            log.info("[DualIndexCleaner] BM25 索引清理成功 docId={}", docId);
        } catch (Throwable e) {
            bm25Ok = false;
            String bm25Error = "BM25 清理失败: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            error = error == null ? bm25Error : error + "; " + bm25Error;
            log.warn("[DualIndexCleaner] BM25 索引清理失败 docId={} err={}", docId, e.toString());
        }

        return new CleanResult(vectorOk, bm25Ok, error);
    }

    /**
     * 双索引清理结果。
     *
     * @param vectorOk Milvus 向量分片是否删除成功
     * @param bm25Ok   BM25 倒排是否删除成功
     * @param error    失败原因（成功为 null）
     */
    public record CleanResult(boolean vectorOk, boolean bm25Ok, String error) {

        /** 两路均成功。 */
        public boolean ok() {
            return vectorOk && bm25Ok;
        }
    }
}
