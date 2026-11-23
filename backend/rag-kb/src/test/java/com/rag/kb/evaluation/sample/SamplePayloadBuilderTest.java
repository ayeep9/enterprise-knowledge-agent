package com.rag.kb.evaluation.sample;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.rag.retrieve.HybridChunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 样本载荷构建单测（P23 门禁②：样本元信息完整、可复现）。
 */
class SamplePayloadBuilderTest {

    private final SamplePayloadBuilder builder = new SamplePayloadBuilder(new ObjectMapper());

    private static HybridChunk chunk(long docId, int index, double vector, double bm25, String content) {
        return new HybridChunk(docId, index, "员工手册", content, vector, bm25,
                vector + bm25, vector > 0 && bm25 > 0 ? "both" : (vector > 0 ? "vector" : "bm25"));
    }

    @Test
    void splitsRecallIntoVectorAndBm25AndKeepsSignatures() {
        List<HybridChunk> chunks = List.of(
                chunk(157L, 0, 0.72, 0.0, "正文一"),
                chunk(157L, 1, 0.0, 3.88, "正文二"),
                chunk(174L, 2, 0.61, 1.23, "正文三"));
        RetrievalSamplePayload payload = builder.build("kb-a", "exp1", "variant-A", "请假的流程是什么？",
                "sig-strategy", "sig-experiment", "HIT_L1", "trace-1", 88, chunks, 5);

        assertEquals("kb-a", payload.kbId());
        assertEquals("exp1", payload.expId());
        assertEquals("variant-A", payload.version());
        assertEquals("sig-strategy", payload.strategySig());
        assertEquals("sig-experiment", payload.experimentSig());
        assertEquals("HIT_L1", payload.cacheStatus());
        assertEquals("trace-1", payload.traceId());
        assertEquals(88, payload.latencyMs());
        assertEquals(3, payload.hitCount());
        assertTrue(payload.recallJson().contains("\"vector\""));
        assertTrue(payload.recallJson().contains("\"bm25\""));
        assertTrue(payload.recallJson().contains("157"));
        assertTrue(payload.fusedJson().contains("正文三"));
    }

    @Test
    void fusedIsTruncatedToTopN() {
        List<HybridChunk> chunks = List.of(
                chunk(1L, 0, 0.5, 0, "a"), chunk(2L, 0, 0.4, 0, "b"), chunk(3L, 0, 0.3, 0, "c"));
        RetrievalSamplePayload payload = builder.build("kb-a", "baseline", "baseline", "q",
                null, null, "MISS", "t", 10, chunks, 2);

        assertEquals(3, payload.hitCount());
        assertTrue(payload.fusedJson().contains("\"docId\":1"));
        assertTrue(payload.fusedJson().contains("\"docId\":2"));
        assertTrue(!payload.fusedJson().contains("\"docId\":3"));
    }

    @Test
    void longContentAndQueryAreTruncated() {
        String longContent = "x".repeat(5_000);
        String longQuery = "q".repeat(3_000);
        RetrievalSamplePayload payload = builder.build("kb-a", "baseline", "baseline", longQuery,
                null, null, "MISS", "t", 1,
                List.of(chunk(1L, 0, 0.5, 0, longContent)), 5);

        assertEquals(1_000, payload.query().length());
        assertTrue(payload.fusedJson().contains("x".repeat(2_000)));
        assertTrue(!payload.fusedJson().contains("x".repeat(2_001)));
    }

    @Test
    void emptyChunksBuildEmptyArrays() {
        RetrievalSamplePayload payload = builder.build("kb-a", "baseline", "baseline", "q",
                null, null, "BYPASS", "t", 0, List.of(), 5);

        assertEquals(0, payload.hitCount());
        assertEquals("{\"vector\":[],\"bm25\":[]}", payload.recallJson());
        assertEquals("[]", payload.fusedJson());
    }

    @Test
    void negativeLatencyIsClampedToZero() {
        RetrievalSamplePayload payload = builder.build("kb-a", "baseline", "baseline", "q",
                null, null, "MISS", "t", -9, List.of(chunk(1L, 0, 0.1, 0, "a")), 1);
        assertEquals(0, payload.latencyMs());
    }
}
