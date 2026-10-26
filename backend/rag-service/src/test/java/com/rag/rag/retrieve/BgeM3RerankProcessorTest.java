package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import com.rag.rag.embedding.EmbeddingClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P8 门禁①⑤：BGE-M3 语义重排专项单测。
 * 覆盖：按 query 语义余弦重排（覆盖融合顺序）、送排候选受 max-candidates 约束、
 * embedding 返回条数不一致时抛异常（触发上层熔断降级）、余弦函数边界（零向量/维度不一致）。
 */
class BgeM3RerankProcessorTest {

    /**
     * 伪 Embedding：按文本特征返回固定向量。
     * "问:A" 与 "语义A" → [1,0]；"语义B" → [0,1]；query → [1,0]。
     */
    private EmbeddingClient embedder() {
        return embedder(new ArrayList<>());
    }

    /**
     * 记录调用入参的伪 Embedding。
     *
     * @param seen 记录收到的文本列表
     * @return 客户端
     */
    private EmbeddingClient embedder(List<String> seen) {
        return new EmbeddingClient() {
            @Override
            public List<List<Float>> embed(List<String> texts) {
                seen.addAll(texts);
                List<List<Float>> out = new ArrayList<>();
                for (String s : texts) {
                    out.add(s.contains("B") ? List.of(0.0f, 1.0f) : List.of(1.0f, 0.0f));
                }
                return out;
            }

            @Override
            public List<Float> embedOne(String text) {
                return List.of(1.0f, 0.0f);
            }

            @Override
            public int dimension() {
                return 2;
            }
        };
    }

    private HybridChunk chunk(long docId, String content) {
        return new HybridChunk(docId, 0, "t", content, 0.1, 0.0, 0.5, "both");
    }

    @Test
    void rerank_promotesSemanticallyRelatedChunk() throws Exception {
        BgeM3RerankProcessor processor = new BgeM3RerankProcessor(embedder(), new RetrievalProperties());
        List<HybridChunk> fused = List.of(chunk(1L, "语义B 无关内容"), chunk(2L, "语义A 相关"));
        List<HybridChunk> out = processor.rerank("语义A 问题", fused);

        assertEquals(2, out.size());
        assertEquals(2L, out.get(0).docId(), "语义更接近的片段应被提到首位（覆盖融合顺序）");
        assertEquals("bge-m3", processor.name());
    }

    @Test
    void rerank_respectsMaxCandidates() throws Exception {
        RetrievalProperties props = new RetrievalProperties();
        props.getRerank().setMaxCandidates(2);
        List<String> seen = new ArrayList<>();
        BgeM3RerankProcessor processor = new BgeM3RerankProcessor(embedder(seen), props);

        List<HybridChunk> fused = List.of(chunk(1L, "A1"), chunk(2L, "A2"), chunk(3L, "A3"), chunk(4L, "A4"));
        List<HybridChunk> out = processor.rerank("q", fused);

        assertEquals(3, seen.size(), "1 条 query + 2 条候选 = 3 次文本，实际收到 " + seen.size());
        assertEquals(4, out.size(), "超出候选上限的尾部应保留（不丢片段，仅不精排）");
    }

    @Test
    void rerank_embeddingCountMismatchThrows() {
        EmbeddingClient bad = new EmbeddingClient() {
            @Override
            public List<List<Float>> embed(List<String> texts) {
                return List.of(List.of(1.0f, 0.0f));
            }

            @Override
            public List<Float> embedOne(String text) {
                return List.of(1.0f, 0.0f);
            }

            @Override
            public int dimension() {
                return 2;
            }
        };
        BgeM3RerankProcessor processor = new BgeM3RerankProcessor(bad, new RetrievalProperties());
        assertThrows(IllegalStateException.class,
                () -> processor.rerank("q", List.of(chunk(1L, "A"), chunk(2L, "B"))),
                "条数不一致必须抛异常，交由编排器熔断降级");
    }

    @Test
    void cosine_handlesEdgeCases() {
        assertEquals(1.0, BgeM3RerankProcessor.cosine(List.of(1.0f, 0.0f), List.of(2.0f, 0.0f)), 1e-6);
        assertEquals(0.0, BgeM3RerankProcessor.cosine(List.of(0.0f, 0.0f), List.of(1.0f, 0.0f)), 1e-9,
                "零向量返回 0，不产生 NaN");
        assertEquals(0.0, BgeM3RerankProcessor.cosine(List.of(1.0f), List.of(1.0f, 0.0f)), 1e-9,
                "维度不一致返回 0，不抛异常");
        assertTrue(BgeM3RerankProcessor.cosine(null, List.of(1.0f)) == 0.0);
    }

    @Test
    void rerank_emptyCandidatesReturnsEmpty() throws Exception {
        BgeM3RerankProcessor processor = new BgeM3RerankProcessor(embedder(), new RetrievalProperties());
        assertTrue(processor.rerank("q", List.of()).isEmpty());
    }
}
