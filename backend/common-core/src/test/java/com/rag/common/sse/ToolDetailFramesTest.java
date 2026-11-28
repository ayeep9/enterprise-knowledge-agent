package com.rag.common.sse;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ============================================================================
 * P30 / F4：ToolDetailFrames 组装单测
 * ----------------------------------------------------------------------------
 * 验收点：TOOL_CALL 只登记待配对入参，TOOL_RESULT 才产出帧；入参/出参摘要限长；
 * 非工具 step 不产出帧。
 * ============================================================================
 */
class ToolDetailFramesTest {

    @Test
    void pairsCallAndResultIntoOneFrame() {
        Map<String, Map<String, Object>> pending = new LinkedHashMap<>();

        assertThat(ToolDetailFrames.frame("TOOL_CALL",
                Map.of("tool", "knowledge_retrieval", "input", Map.of("query", " 退款  政策 ")), pending))
                .isNull();
        assertThat(pending).containsKey("knowledge_retrieval");

        Map<String, Object> frame = ToolDetailFrames.frame("TOOL_RESULT",
                Map.of("tool", "knowledge_retrieval", "outputSummary", "命中 3 条", "latencyMs", 33L), pending);

        assertThat(frame).containsEntry("tool", "knowledge_retrieval")
                .containsEntry("result", "命中 3 条")
                .containsEntry("latencyMs", 33L);
        assertThat(String.valueOf(frame.get("args"))).contains("退款 政策");
        assertThat(pending).isEmpty();
    }

    @Test
    void returnsNullForNonToolStep() {
        assertThat(ToolDetailFrames.frame("DECISION", Map.of("thought", "x"), new LinkedHashMap<>())).isNull();
        assertThat(ToolDetailFrames.frame("TOOL_RESULT", Map.of("outputSummary", "x"), new LinkedHashMap<>())).isNull();
    }

    @Test
    void summarizeCompactsWhitespaceAndTruncates() {
        assertThat(ToolDetailFrames.summarize(" a \n b\t c ")).isEqualTo("a b c");
        String longText = "x".repeat(400);
        String summary = ToolDetailFrames.summarize(longText);
        assertThat(summary).hasSize(301).endsWith("…");
    }
}
