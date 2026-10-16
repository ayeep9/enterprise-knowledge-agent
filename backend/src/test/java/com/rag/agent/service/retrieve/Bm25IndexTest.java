package com.rag.agent.service.retrieve;

import com.rag.agent.service.vector.MilvusVectorStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bm25Index 单元测试：jieba 分词倒排索引 + Okapi BM25 打分 + 权限过滤。
 * 不依赖 Milvus/Redis/MySQL，纯内存。
 */
class Bm25IndexTest {

    /** 被测索引（每次测试新建，避免状态串扰） */
    private Bm25Index index;

    /**
     * 构造样例切片：doc1=员工手册（请假），doc2=产品手册（定价），doc3=运维规范（发布窗口）。
     */
    @BeforeEach
    void setUp() {
        // P3 项8：Bm25Index 构造注入 Tokenizer，单测默认用 jieba 分词器（与线上默认一致）
        index = new Bm25Index(new JiebaTokenizer());
        index.indexRows(List.of(
                new MilvusVectorStore.ChunkRow(1L, 0, "员工请假流程：提交申请后由直属主管审批，再报HR备案。年假5天起。", "员工手册", List.of()),
                new MilvusVectorStore.ChunkRow(2L, 0, "产品定价：标准版每月99元，企业版每月399元，含知识库与权限管理。", "产品手册", List.of()),
                new MilvusVectorStore.ChunkRow(3L, 0, "发布窗口为每周三22点到24点，变更需要审批，回滚按预案执行。", "运维规范", List.of())
        ));
    }

    @Test
    void queryLeave_hitsHandbookFirst() {
        List<ScoredChunk> hits = index.search("请假流程是什么", Set.of(1L, 2L, 3L), 5);
        assertTrue(!hits.isEmpty(), "应至少命中 1 片");
        assertEquals(1L, hits.get(0).docId(), "请假问题应命中员工手册 docId=1");
    }

    @Test
    void queryPricing_hitsProductManual() {
        List<ScoredChunk> hits = index.search("企业版定价多少钱", Set.of(1L, 2L, 3L), 5);
        assertEquals(2L, hits.get(0).docId(), "定价问题应命中产品手册 docId=2");
    }

    @Test
    void permissionFilter_excludesUnauthorizedDoc() {
        // 用户只有 docId=1 的权限，搜「定价」时不得返回 docId=2
        List<ScoredChunk> hits = index.search("定价多少钱", Set.of(1L), 5);
        assertTrue(hits.stream().noneMatch(h -> h.docId() == 2L), "无权限文档不得出现在结果中");
    }

    @Test
    void removeByDoc_dropsDocs() {
        index.removeByDocId(1L);
        List<ScoredChunk> hits = index.search("请假", Set.of(1L, 2L, 3L), 5);
        assertTrue(hits.stream().noneMatch(h -> h.docId() == 1L), "删除后 docId=1 不应再被命中");
    }
}
