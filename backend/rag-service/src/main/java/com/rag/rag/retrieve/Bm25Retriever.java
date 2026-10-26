package com.rag.rag.retrieve;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * 关键词召回通道 Bm25Retriever（P8 新增）
 * ----------------------------------------------------------------------------
 * 链路：query → Tokenizer（jieba/hanlp）→ 内存 BM25 倒排 topK（权限集合内存过滤）。
 *
 * 说明：BM25 索引为进程内结构（Bm25Index），文档上传/删除时增量维护；
 *   新进程首次检索 BM25 命中为 0 属预期（与 P7 一致），不影响向量路。
 *
 * 演示代码（Demo）：内存倒排；生产推荐写法（Prod）：ES/OpenSearch 持久化倒排，
 *   权限过滤下推为 query filter，df/avgdl 增量维护。
 * ============================================================================
 */
@Component
public class Bm25Retriever implements RetrievalChannel {

    /** BM25 内存倒排索引 */
    private final Bm25Index bm25Index;

    /**
     * Spring 构造注入。
     *
     * @param bm25Index BM25 索引
     */
    public Bm25Retriever(Bm25Index bm25Index) {
        this.bm25Index = bm25Index;
    }

    /** {@inheritDoc} */
    @Override
    public String name() {
        return "bm25";
    }

    /** {@inheritDoc} */
    @Override
    public List<ScoredChunk> recall(String query, Set<Long> visibleDocIds, int topK) {
        return bm25Index.search(query, visibleDocIds, topK);
    }
}
