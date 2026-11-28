package com.rag.bridge.langchain4j.stream;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ============================================================================
 * P30 / F4：tool_detail 帧单测
 * ----------------------------------------------------------------------------
 * 覆盖三点：
 *   1. 开关打开时 tool_detail 跟工具事件一起按序输出，字段齐全；
 *   2. 开关关闭时不输出明细帧（原 SSE 协议不变）；
 *   3. 流结束后不再补发明细帧（终态门控）。
 * ============================================================================
 */
class SseStreamHandleToolDetailTest {

    private static SseStreamHandle handle(List<SseStreamPacket> packets,
                                           boolean toolEvents, boolean toolDetail) {
        return new SseStreamHandle("stream-1", "trace-1", 9L, packets::add,
                new SseStreamListener() {
                }, toolEvents, toolDetail, System.currentTimeMillis());
    }

    @Test
    void emitsToolDetailAfterToolResultWhenEnabled() {
        List<SseStreamPacket> packets = new ArrayList<>();
        SseStreamHandle handle = handle(packets, true, true);

        String callId = handle.toolCall("knowledge_retrieval", Map.of("query", "退款政策"));
        handle.toolResult("knowledge_retrieval", callId, "命中 3 条", 42L);
        handle.toolDetail("knowledge_retrieval", callId, "query=退款政策", "命中 3 条", 42L);

        assertThat(packets).extracting(SseStreamPacket::getEvent)
                .containsExactly("tool_call", "tool_result", "tool_detail");
        assertThat(packets).extracting(SseStreamPacket::getSeq).containsExactly(1L, 2L, 3L);

        SseStreamPacket detail = packets.get(2);
        assertThat(detail.getData())
                .containsEntry("tool", "knowledge_retrieval")
                .containsEntry("callId", callId)
                .containsEntry("args", "query=退款政策")
                .containsEntry("result", "命中 3 条")
                .containsEntry("latencyMs", 42L);
    }

    @Test
    void suppressesToolDetailWhenSwitchOff() {
        List<SseStreamPacket> packets = new ArrayList<>();
        SseStreamHandle handle = handle(packets, true, false);

        String callId = handle.toolCall("knowledge_retrieval", Map.of("query", "q"));
        handle.toolResult("knowledge_retrieval", callId, "ok", 8L);
        handle.toolDetail("knowledge_retrieval", callId, "q", "ok", 8L);

        assertThat(packets).extracting(SseStreamPacket::getEvent)
                .containsExactly("tool_call", "tool_result");
    }

    @Test
    void ignoresToolDetailAfterCancel() {
        List<SseStreamPacket> packets = new ArrayList<>();
        SseStreamHandle handle = handle(packets, true, true);
        handle.cancel("client_disconnected");

        handle.toolDetail("knowledge_retrieval", "call-1", "q", "ok", 5L);

        // cancel 只置终态并回调监听器，不下发 completion；终态后补发的明细帧必须被丢弃
        assertThat(packets).isEmpty();
        assertThat(packets).extracting(SseStreamPacket::getEvent).doesNotContain("tool_detail");
    }
}
