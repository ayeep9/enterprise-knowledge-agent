package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseStreamEvent;
import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamSink;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** P32 门禁③：SSE 注册/注销、停机 close 帧、拒绝标记。 */
class GracefulSseRegistryTest {

    private SseStreamPacket packet(long seq) {
        return SseStreamPacket.of(SseStreamEvent.CHUNK, "trace-1", 99L, seq, Map.of("text", "hi"));
    }

    @Test
    void registerTracksActiveAndDelegatesEmits() {
        GracefulSseRegistry registry = new GracefulSseRegistry();
        SseEmitter emitter = mock(SseEmitter.class);
        List<SseStreamPacket> received = new ArrayList<>();
        SseStreamSink delegate = received::add;

        SseStreamSink sink = registry.register("trace-1", 99L, "alice", emitter, delegate);
        sink.emit(packet(1));
        sink.emit(packet(3));

        assertThat(received).hasSize(2);
        assertThat(registry.activeCount()).isEqualTo(1);
        assertThat(registry.status()).containsEntry("opened", 1L).containsEntry("active", 1);
        verify(emitter, never()).complete();
    }

    @Test
    void completionCallbackUnregisters() {
        GracefulSseRegistry registry = new GracefulSseRegistry();
        SseEmitter emitter = mock(SseEmitter.class);
        registry.register("trace-1", 99L, "alice", emitter, p -> { });

        ArgumentCaptor<Runnable> captor = ArgumentCaptor.forClass(Runnable.class);
        verify(emitter).onCompletion(captor.capture());
        captor.getValue().run();

        assertThat(registry.activeCount()).isZero();
    }

    @Test
    void beginShutdownMarksDrainingAndDrainPushesCloseFrame() throws Exception {
        GracefulSseRegistry registry = new GracefulSseRegistry();
        SseEmitter emitter = mock(SseEmitter.class);
        registry.register("trace-1", 99L, "alice", emitter, p -> { });

        int active = registry.beginShutdown();
        int drained = registry.drain(1000);

        assertThat(active).isEqualTo(1);
        assertThat(drained).isEqualTo(1);
        assertThat(registry.isDraining()).isTrue();
        assertThat(registry.activeCount()).isZero();
        assertThat(registry.status()).containsEntry("drained", 1L);
        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
    }

    @Test
    void sendFailureFallsBackToCompleteWithError() throws Exception {
        GracefulSseRegistry registry = new GracefulSseRegistry();
        SseEmitter emitter = mock(SseEmitter.class);
        registry.register("trace-1", 99L, "alice", emitter, p -> { });
        org.mockito.Mockito.doThrow(new IllegalStateException("closed"))
                .when(emitter).send(any(SseEmitter.SseEventBuilder.class));

        int drained = registry.drain(1000);

        assertThat(drained).isZero();
        verify(emitter).completeWithError(any(java.io.UncheckedIOException.class));
    }

    @Test
    void drainWithoutStreamsIsNoop() {
        GracefulSseRegistry registry = new GracefulSseRegistry();
        assertThat(registry.drain(1000)).isZero();
        assertThat(registry.isDraining()).isFalse();
    }
}
