package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseStreamEvent;
import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamSink;
import com.rag.bridge.langchain4j.stream.StreamRouteProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P16 门禁②③：调试记录器的报文记录、seq 连续性、终态/断连、开关与环形淘汰。
 */
class StreamDebugRecorderTest {

    private StreamRouteProperties properties;
    private StreamDebugRecorder recorder;
    private final List<SseStreamPacket> forwarded = new ArrayList<>();

    @BeforeEach
    void setUp() {
        properties = new StreamRouteProperties();
        recorder = new StreamDebugRecorder(properties);
        forwarded.clear();
    }

    private SseStreamSink collecting() {
        return forwarded::add;
    }

    private static SseStreamPacket meta(long seq) {
        return SseStreamPacket.of(SseStreamEvent.META, "t-1", 9L, seq, Map.of("model", "qwen3-4b"));
    }

    private static SseStreamPacket chunk(long seq, String text) {
        return SseStreamPacket.of(SseStreamEvent.CHUNK, "t-1", 9L, seq, Map.of("text", text, "index", seq));
    }

    private static SseStreamPacket completion(long seq, String reply) {
        return SseStreamPacket.of(SseStreamEvent.COMPLETION, "t-1", 9L, seq,
                Map.of("reply", reply, "chars", reply.length()));
    }

    @Test
    void recordsEventsAndSequence() {
        SseStreamSink sink = recorder.wrap("t-1", 9L, "alice", "你好", collecting());
        sink.emit(meta(1));
        sink.emit(chunk(2, "你好"));
        sink.emit(chunk(3, "世界"));
        sink.emit(completion(4, "你好世界"));

        assertThat(forwarded).hasSize(4);
        Map<String, Object> detail = recorder.detail("t-1");
        assertThat(detail).isNotNull();
        assertThat(detail.get("eventCount")).isEqualTo(4);
        assertThat(detail.get("chunkCount")).isEqualTo(2);
        assertThat(detail.get("totalChars")).isEqualTo(8L);
        assertThat(detail.get("status")).isEqualTo("COMPLETED");
        assertThat(detail.get("seqMonotonic")).isEqualTo(true);
        assertThat(detail.get("sessionId")).isEqualTo(9L);
        assertThat(detail.get("user")).isEqualTo("alice");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> events = (List<Map<String, Object>>) detail.get("events");
        assertThat(events).hasSize(4);
        assertThat(events.get(0).get("event")).isEqualTo("meta");
        assertThat(events.get(1).get("chars")).isEqualTo(2);
        assertThat(events.get(3).get("text")).isEqualTo("你好世界");
        assertThat((Long) events.get(1).get("deltaMs")).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void disabledReturnsOriginalSinkAndRecordsNothing() {
        properties.getDebug().setEnabled(false);
        SseStreamSink delegate = collecting();
        SseStreamSink sink = recorder.wrap("t-off", 9L, "alice", "你好", delegate);

        assertThat(sink).isSameAs(delegate);
        sink.emit(meta(1));
        assertThat(forwarded).hasSize(1);
        assertThat(recorder.list(null, 0)).isEmpty();
        assertThat(recorder.detail("t-off")).isNull();
        assertThat(recorder.status().get("enabled")).isEqualTo(false);
        // 关闭后审计埋点也不应报错/建档
        recorder.noteAudit("t-off", "COMPLETED", "x");
        assertThat(recorder.detail("t-off")).isNull();
    }

    @Test
    void auditNoteMarksInterruptedAndKeepsReason() {
        SseStreamSink sink = recorder.wrap("t-cancel", 9L, "alice", "你好", collecting());
        sink.emit(meta(1));
        recorder.noteAudit("t-cancel", "INTERRUPTED", "客户端提前断开");

        Map<String, Object> detail = recorder.detail("t-cancel");
        assertThat(detail.get("status")).isEqualTo("INTERRUPTED");
        assertThat(detail.get("auditStatus")).isEqualTo("INTERRUPTED");
        assertThat(detail.get("auditDetail")).isEqualTo("客户端提前断开");
        assertThat((Long) detail.get("endedAt")).isPositive();
    }

    @Test
    void detectsSequenceAnomaly() {
        SseStreamSink sink = recorder.wrap("t-gap", 9L, "alice", "你好", collecting());
        sink.emit(meta(1));
        sink.emit(chunk(3, "跳号"));

        Map<String, Object> detail = recorder.detail("t-gap");
        assertThat(detail.get("seqMonotonic")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<Long> anomalies = (List<Long>) detail.get("seqAnomalies");
        assertThat(anomalies).containsExactly(3L);
    }

    @Test
    void errorPacketRecordsCodeAndStatus() {
        SseStreamSink sink = recorder.wrap("t-err", 9L, "alice", "你好", collecting());
        sink.emit(meta(1));
        sink.emit(SseStreamPacket.error("t-err", 9L, 2, 6105, "MODEL_UNAVAILABLE", "模型不可用", Map.of()));

        Map<String, Object> detail = recorder.detail("t-err");
        assertThat(detail.get("status")).isEqualTo("FAILED");
        assertThat(detail.get("errorCode")).isEqualTo(6105);
        assertThat(detail.get("errorType")).isEqualTo("MODEL_UNAVAILABLE");
    }

    @Test
    void evictsOldestWhenExceedingMaxEntries() {
        properties.getDebug().setMaxEntries(10);
        for (int i = 0; i < 12; i++) {
            recorder.wrap("t-" + i, (long) i, "alice", "q", collecting());
        }
        assertThat(recorder.status().get("traces")).isEqualTo(10);
        assertThat((Long) recorder.status().get("droppedTraces")).isEqualTo(2L);
        assertThat(recorder.detail("t-0")).isNull();
        assertThat(recorder.detail("t-11")).isNotNull();
    }

    @Test
    void listFiltersBySessionAndHonoursLimit() {
        properties.getDebug().setListLimit(2);
        recorder.wrap("a-1", 1L, "alice", "q1", collecting());
        recorder.wrap("a-2", 1L, "alice", "q2", collecting());
        recorder.wrap("b-1", 2L, "bob", "q3", collecting());

        assertThat(recorder.list(null, 0)).hasSize(2);
        // 倒序：最新在前
        assertThat(recorder.list(1L, 0)).extracting(m -> m.get("traceId")).containsExactly("a-2", "a-1");
        assertThat(recorder.list(2L, 1)).extracting(m -> m.get("traceId")).containsExactly("b-1");
    }

    @Test
    void clearDropsAllTraces() {
        recorder.wrap("t-1", 9L, "alice", "你好", collecting());
        assertThat(recorder.clear()).isEqualTo(1);
        assertThat(recorder.list(null, 0)).isEmpty();
    }
}