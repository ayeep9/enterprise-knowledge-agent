package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.vector.MilvusVectorStore;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * P8 门禁⑤：融合内容去重单测。
 * 回归场景：知识库存在「同一文档多次上传」的多副本（不同 docId 同内容），
 * 融合结果会被各副本同序号片段占满 topN，片段多样性下降。
 */
class HybridRetrieverDedupeTest {

    private EmbeddingClient embedding() {
        EmbeddingClient client = Mockito.mock(EmbeddingClient.class);
        try {
            when(client.embedOne(anyString())).thenReturn(List.of(0.1f, 0.2f));
        } catch (Exception ignored) {
            // mock 声明异常不影响
        }
        return client;
    }

    private Bm25Index emptyBm25() {
        Bm25Index index = Mockito.mock(Bm25Index.class);
        when(index.search(anyString(), Mockito.anySet(), anyInt())).thenReturn(List.of());
        return index;
    }

    /** 直通重排器（不改变顺序，隔离去重逻辑） */
    private List<Reranker> passThroughReranker() {
        return List.of(new Reranker() {
            @Override
            public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
                return candidates;
            }

            @Override
            public String name() {
                return "bge-m3";
            }
        });
    }

    @Test
    void duplicateContentCollapsedToHighestRanked() {
        MilvusVectorStore store = Mockito.mock(MilvusVectorStore.class);
        when(store.search(Mockito.anyList(), anyInt(), anyString())).thenReturn(List.of(
                new MilvusVectorStore.RetrievedChunk(10L, 0, "员工手册", "员工手册（V2.1）第一章 总则", 0.90f),
                new MilvusVectorStore.RetrievedChunk(11L, 0, "员工手册", "员工手册（V2.1）第一章 总则", 0.88f),
                new MilvusVectorStore.RetrievedChunk(12L, 0, "员工手册", "第三章 请假流程 员工请假统一走 OA", 0.80f)));

        RetrievalProperties props = new RetrievalProperties();
        props.setRerankTopN(5);
        HybridRetriever retriever = new HybridRetriever(embedding(), store, emptyBm25(), props,
                passThroughReranker());

        List<HybridChunk> out = retriever.retrieve("请假流程", Set.of(10L, 11L, 12L));

        assertEquals(2, out.size(), "同内容多副本应折叠为一片，实际=" + out.size());
        assertEquals(10L, out.get(0).docId(), "保留排名最高的副本");
        assertTrue(out.stream().anyMatch(c -> c.docId() == 12L), "不同内容片段必须保留");
    }

    @Test
    void blankContentNotDedupedAcrossChunks() {
        MilvusVectorStore store = Mockito.mock(MilvusVectorStore.class);
        when(store.search(Mockito.anyList(), anyInt(), anyString())).thenReturn(List.of(
                new MilvusVectorStore.RetrievedChunk(21L, 0, "空片", "", 0.90f),
                new MilvusVectorStore.RetrievedChunk(22L, 0, "空片", "  ", 0.80f)));

        RetrievalProperties props = new RetrievalProperties();
        props.setRerankTopN(5);
        HybridRetriever retriever = new HybridRetriever(embedding(), store, emptyBm25(), props,
                passThroughReranker());

        List<HybridChunk> out = retriever.retrieve("请假流程", Set.of(21L, 22L));

        assertEquals(2, out.size(), "空内容按 docId:chunkIndex 视为唯一，不误删");
    }
}
