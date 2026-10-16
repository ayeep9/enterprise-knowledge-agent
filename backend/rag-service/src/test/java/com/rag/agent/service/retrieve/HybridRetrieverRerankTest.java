package com.rag.agent.service.retrieve;

import com.rag.agent.config.RetrievalProperties;
import com.rag.agent.service.embedding.EmbeddingClient;
import com.rag.agent.service.vector.MilvusVectorStore;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * P2 项6：Reranker 策略切换与降级单测。
 * 覆盖：配置 rag.retrieval.reranker=llm 时若 LLM 打分抛异常，回退 demo（jieba 词重叠）策略，
 * 不阻断问答主链路。
 */
class HybridRetrieverRerankTest {

    /**
     * 构造被测 HybridRetriever（向量路空，BM25 路给一个片段，直达精排）。
     *
     * @param props    检索配置
     * @param rerankers 精排器列表
     * @return HybridRetriever
     */
    private HybridRetriever build(RetrievalProperties props, List<Reranker> rerankers) {
        EmbeddingClient embedding = Mockito.mock(EmbeddingClient.class);
        MilvusVectorStore vector = Mockito.mock(MilvusVectorStore.class);
        Bm25Index bm25 = Mockito.mock(Bm25Index.class);
        try {
            when(embedding.embedOne(Mockito.anyString())).thenReturn(List.of(0.1f, 0.2f));
        } catch (Exception ignored) {
        }
        when(bm25.search(Mockito.anyString(), Mockito.anySet(), Mockito.anyInt()))
                .thenReturn(List.of(new ScoredChunk(1L, 0, "手册", "请假流程", 3.0)));
        return new HybridRetriever(embedding, vector, bm25, props, rerankers);
    }

    @Test
    void llmRerankThrows_fallsBackToDemo() {
        RetrievalProperties props = new RetrievalProperties();
        props.setReranker("llm");
        props.setRerankTopN(5);

        // llm 精排器：故意抛异常
        Reranker llm = new Reranker() {
            @Override
            public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
                throw new RuntimeException("LLM 网关超时");
            }

            @Override
            public String name() {
                return "llm";
            }
        };
        // demo 精排器：打标记，便于断言确实走到了它
        List<HybridChunk> demoOut = new ArrayList<>();
        demoOut.add(new HybridChunk(99L, 0, "fallback", "demo", 0, 0, 1.0, "bm25"));
        Reranker demo = new Reranker() {
            @Override
            public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
                return demoOut;
            }

            @Override
            public String name() {
                return "demo";
            }
        };

        HybridRetriever retriever = build(props, List.of(llm, demo));
        List<HybridChunk> out = retriever.retrieve("请假", Set.of(1L));

        assertEquals(1, out.size(), "回退后应返回 demo 精排结果");
        assertEquals(99L, out.get(0).docId(), "应命中 demo 降级输出，而非原始融合结果");
    }

    @Test
    void demoRerank_selectedByConfig() {
        RetrievalProperties props = new RetrievalProperties();
        props.setReranker("demo");
        List<HybridChunk> demoOut = new ArrayList<>();
        demoOut.add(new HybridChunk(7L, 0, "d", "c", 0, 0, 1.0, "bm25"));
        Reranker demo = new Reranker() {
            @Override
            public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
                return demoOut;
            }

            @Override
            public String name() {
                return "demo";
            }
        };
        HybridRetriever retriever = build(props, List.of(demo));
        List<HybridChunk> out = retriever.retrieve("请假", Set.of(1L));
        assertTrue(out.stream().anyMatch(c -> c.docId() == 7L));
    }
}
