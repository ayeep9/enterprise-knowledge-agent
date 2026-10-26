package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.vector.MilvusVectorStore;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P8 门禁③⑤：多级降级 + 熔断专项单测。
 * 覆盖三条降级链：
 *   1. 重排连续失败达阈值 → 熔断打开 → 期间跳过重排直接返回融合排序（问答不中断）；
 *   2. hybrid.enabled=false → 退回纯向量（P7 基线），且不触发 BM25 召回；
 *   3. 向量通道异常 → 单路 BM25 兜底返回，不抛异常。
 */
class HybridRetrieverDegradeTest {

    /** 向量路返回两片：0.90 在前，0.30 在后 */
    private MilvusVectorStore vectorStore() {
        MilvusVectorStore store = Mockito.mock(MilvusVectorStore.class);
        when(store.search(Mockito.anyList(), anyInt(), anyString())).thenReturn(List.of(
                new MilvusVectorStore.RetrievedChunk(1L, 0, "手册", "向量第一", 0.90f),
                new MilvusVectorStore.RetrievedChunk(2L, 0, "手册", "向量第二", 0.30f)));
        return store;
    }

    private EmbeddingClient embedding() {
        EmbeddingClient client = Mockito.mock(EmbeddingClient.class);
        try {
            when(client.embedOne(anyString())).thenReturn(List.of(0.1f, 0.2f));
        } catch (Exception ignored) {
            // mock 声明异常不影响
        }
        return client;
    }

    private Bm25Index bm25() {
        Bm25Index index = Mockito.mock(Bm25Index.class);
        when(index.search(anyString(), Mockito.anySet(), anyInt()))
                .thenReturn(List.of(new ScoredChunk(3L, 0, "手册", "BM25 命中", 5.0)));
        return index;
    }

    /**
     * 构造失败重排器（bge-m3）与兜底重排器（demo）。
     *
     * @param failCount 记录 bge-m3 被调用次数
     * @param demoCount 记录 demo 被调用次数
     * @return 重排器列表
     */
    private List<Reranker> rerankers(AtomicInteger failCount, AtomicInteger demoCount) {
        Reranker bge = new Reranker() {
            @Override
            public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
                failCount.incrementAndGet();
                throw new IllegalStateException("Ollama 503");
            }

            @Override
            public String name() {
                return "bge-m3";
            }
        };
        Reranker demo = new Reranker() {
            @Override
            public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
                demoCount.incrementAndGet();
                return List.of(new HybridChunk(77L, 0, "fallback", "demo", 0, 0, 1.0, "bm25"));
            }

            @Override
            public String name() {
                return "demo";
            }
        };
        return List.of(bge, demo);
    }

    @Test
    void rerankFails_breakerOpensAfterThreshold_thenSkipsRerank() {
        RetrievalProperties props = new RetrievalProperties();
        props.setRerankTopN(5);
        AtomicInteger failCount = new AtomicInteger();
        AtomicInteger demoCount = new AtomicInteger();
        HybridRetriever retriever = new HybridRetriever(embedding(), vectorStore(), bm25(), props,
                rerankers(failCount, demoCount));

        // 前 3 次：重排失败 → 熔断计数 1/2/3（阈值 3）→ 返回 demo 兜底
        for (int i = 0; i < 3; i++) {
            List<HybridChunk> out = retriever.retrieve("请假流程", Set.of(1L));
            assertEquals(1, out.size());
            assertEquals(77L, out.get(0).docId(), "重排失败应回退 demo 兜底，问答不中断");
        }
        assertEquals(3, failCount.get());
        assertEquals(3, demoCount.get());

        // 第 4 次：熔断已打开 → 跳过重排，直接返回融合排序（不再是 demo 标记）
        List<HybridChunk> after = retriever.retrieve("请假流程", Set.of(1L));
        assertEquals(3, failCount.get(), "熔断期间不得再调用失败的重排实现");
        assertEquals(3, demoCount.get(), "熔断期间不得再走 demo 兜底");
        assertFalse(after.isEmpty(), "熔断期间仍返回融合排序，问答不受影响");
        assertTrue(after.stream().noneMatch(c -> c.docId() == 77L), "熔断期间应返回融合结果而非兜底标记");
    }

    @Test
    void hybridDisabled_fallsBackToVectorOnly() {
        RetrievalProperties props = new RetrievalProperties();
        props.getHybrid().setEnabled(false);
        Bm25Index bm25 = bm25();
        HybridRetriever retriever = new HybridRetriever(embedding(), vectorStore(), bm25, props,
                rerankers(new AtomicInteger(), new AtomicInteger()));

        List<HybridChunk> out = retriever.retrieve("请假流程", Set.of(1L));

        assertEquals(2, out.size(), "纯向量模式返回向量路全部命中");
        assertEquals(1L, out.get(0).docId(), "应按向量分降序");
        assertTrue(out.stream().allMatch(c -> "vector".equals(c.source())), "纯向量模式 source 全为 vector");
        verify(bm25, never()).search(anyString(), Mockito.anySet(), anyInt());
    }

    @Test
    void vectorChannelFails_bm25SinglePathSurvives() {
        RetrievalProperties props = new RetrievalProperties();
        props.setRerankTopN(5);
        MilvusVectorStore failing = Mockito.mock(MilvusVectorStore.class);
        when(failing.search(Mockito.anyList(), anyInt(), anyString()))
                .thenThrow(new IllegalStateException("Milvus 连接超时"));
        HybridRetriever retriever = new HybridRetriever(embedding(), failing, bm25(), props,
                rerankers(new AtomicInteger(), new AtomicInteger()));

        List<HybridChunk> out = retriever.retrieve("请假流程", Set.of(1L));
        assertFalse(out.isEmpty(), "向量路异常时应由 BM25 单路兜底，不得返回空/抛异常");
        assertTrue(out.stream().anyMatch(c -> c.docId() == 3L || c.docId() == 77L),
                "兜底结果应包含 BM25 命中或 demo 精排标记");
    }

    @Test
    void hybridDisabledAndVectorFails_fallsBackToBm25WhenAllowed() {
        RetrievalProperties props = new RetrievalProperties();
        props.getHybrid().setEnabled(false);
        props.getFallback().setVectorOnly(true);
        MilvusVectorStore failing = Mockito.mock(MilvusVectorStore.class);
        when(failing.search(Mockito.anyList(), anyInt(), anyString()))
                .thenThrow(new IllegalStateException("Milvus 不可用"));
        HybridRetriever retriever = new HybridRetriever(embedding(), failing, bm25(), props, List.of());

        List<HybridChunk> out = retriever.retrieve("请假流程", Set.of(1L));
        assertEquals(1, out.size(), "纯向量模式下向量不可用，且 fallback.vector-only=true → BM25 兜底");
        assertEquals(3L, out.get(0).docId());
    }
}
