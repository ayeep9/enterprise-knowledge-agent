package com.rag.bridge.langchain4j.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SSE 报文文本映射单测（P30 门禁②）：chunk/tool 负载实时脱敏且不改原报文。
 */
class SseStreamPacketMaskTest {

    @Test
    @DisplayName("mapTexts 递归替换 data 文本并保留元信息")
    void mapTextsMasksData() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("text", "电话 13812345678");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("text", "tel 13812345678");
        data.put("items", List.of(nested));

        SseStreamPacket packet = SseStreamPacket.of(SseStreamEvent.CHUNK, "trace-1", 7L, 3L, data);
        SseStreamPacket masked = packet.mapTexts(s -> s.replace("13812345678", "138****5678"));

        assertThat(masked.getSeq()).isEqualTo(3L);
        assertThat(masked.getTraceId()).isEqualTo("trace-1");
        assertThat(masked.getSessionId()).isEqualTo(7L);
        assertThat(masked.getEvent()).isEqualTo("chunk");
        assertThat(masked.getData().get("text")).isEqualTo("tel 138****5678");
        List<?> items = (List<?>) masked.getData().get("items");
        assertThat(((Map<?, ?>) items.get(0)).get("text")).isEqualTo("电话 138****5678");
        // 原报文不被修改
        assertThat(packet.getData().get("text")).isEqualTo("tel 13812345678");
    }

    @Test
    @DisplayName("error 报文 message 也会被映射")
    void mapTextsMasksMessage() {
        SseStreamPacket packet = SseStreamPacket.error("trace-2", 1L, 1L, 5001, "PROVIDER",
                "邮箱 alice@example.com 不可用", Map.of());

        SseStreamPacket masked = packet.mapTexts(s -> s.replace("alice@example.com", "a***@example.com"));

        assertThat(masked.getMessage()).isEqualTo("邮箱 a***@example.com 不可用");
        assertThat(masked.getCode()).isEqualTo(5001);
    }
}
