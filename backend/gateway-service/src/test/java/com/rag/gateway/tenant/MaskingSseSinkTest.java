package com.rag.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.rag.bridge.langchain4j.stream.SseStreamEvent;
import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamSink;
import com.rag.common.tenant.TenantContext;

/**
 * SSE 边界安全脱敏单测（P30 门禁②）：token 被切断的敏感信息也必须掩码。
 */
class MaskingSseSinkTest {

    private final List<SseStreamPacket> out = new ArrayList<>();

    private final SseStreamSink collecting = out::add;

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("手机号被 token 切成多段时，任何 chunk 都不含明文")
    void masksPhoneSplitAcrossChunks() {
        MaskingSseSink sink = new MaskingSseSink(collecting);
        sink.emit(chunk("联系", 1L));
        sink.emit(chunk("手机", 2L));
        sink.emit(chunk("138", 3L));
        sink.emit(chunk("1234", 4L));
        sink.emit(chunk("5678", 5L));
        sink.emit(chunk("，谢谢", 6L));

        String joined = joinedChunks();
        assertThat(joined).doesNotContain("13812345678");
        assertThat(joined).isEqualTo("联系手机138****5678，谢谢");
    }

    @Test
    @DisplayName("完整手机号/邮箱在同一 chunk 内立即掩码")
    void masksWholeSensitiveToken() {
        MaskingSseSink sink = new MaskingSseSink(collecting);
        sink.emit(chunk("手机13812345678 邮箱a@b.com ", 1L));

        String joined = joinedChunks();
        assertThat(joined).doesNotContain("13812345678").doesNotContain("a@b.com");
        assertThat(joined).contains("138****5678");
    }

    @Test
    @DisplayName("completion 的全文 reply 整体掩码")
    void masksCompletionReply() {
        MaskingSseSink sink = new MaskingSseSink(collecting);
        sink.emit(SseStreamPacket.of(SseStreamEvent.COMPLETION, "t", 1L, 2L,
                Map.of("reply", "手机 13812345678，邮箱 alice@example.com")));

        SseStreamPacket completion = out.get(out.size() - 1);
        String reply = String.valueOf(completion.getData().get("reply"));
        assertThat(reply).doesNotContain("13812345678").doesNotContain("alice@example.com");
        assertThat(reply).contains("138****5678");
    }

    @Test
    @DisplayName("租户脱敏关闭时原样透传")
    void passesThroughWhenDesensitizeDisabled() {
        TenantContext.set(TenantContext.DEFAULT_TENANT, true, false);
        MaskingSseSink sink = new MaskingSseSink(collecting);
        sink.emit(chunk("手机13812345678", 1L));

        assertThat(joinedChunks()).isEqualTo("手机13812345678");
    }

    @Test
    @DisplayName("holdTailLength 只扣留尾部敏感字符")
    void holdTailLengthOnlyHoldsSensitiveTail() {
        assertThat(MaskingSseSink.holdTailLength("你好")).isZero();
        assertThat(MaskingSseSink.holdTailLength("你好138")).isEqualTo(3);
        assertThat(MaskingSseSink.holdTailLength("a@b.co")).isEqualTo(6);
    }

    private static SseStreamPacket chunk(String text, long seq) {
        return SseStreamPacket.of(SseStreamEvent.CHUNK, "trace", 9L, seq, Map.of("text", text));
    }

    private String joinedChunks() {
        StringBuilder sb = new StringBuilder();
        for (SseStreamPacket p : out) {
            if ("chunk".equals(p.getEvent())) {
                sb.append(p.getData().get("text"));
            }
        }
        return sb.toString();
    }
}
