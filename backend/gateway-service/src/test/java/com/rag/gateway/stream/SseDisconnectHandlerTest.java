package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseStreamHandle;
import com.rag.bridge.langchain4j.stream.SseStreamListener;
import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P15 门禁③：断连/超时/异常回调均取消底层流，且幂等（正常完成后不误标中断）。
 */
class SseDisconnectHandlerTest {

    private static final class CapturingEmitter extends SseEmitter {
        private Runnable completion;
        private Runnable timeout;
        private Consumer<Throwable> error;

        @Override
        public void onCompletion(Runnable callback) {
            this.completion = callback;
        }

        @Override
        public void onTimeout(Runnable callback) {
            this.timeout = callback;
        }

        @Override
        public void onError(Consumer<Throwable> callback) {
            this.error = callback;
        }
    }

    private static SseStreamHandle handle(List<String> reasons) {
        return new SseStreamHandle("stream-1", "trace-1", 9L, packet -> { }, new SseStreamListener() {
            @Override
            public void onCancelled(SseStreamHandle h, String reason) {
                reasons.add(reason);
            }
        }, true, System.currentTimeMillis());
    }

    @Test
    void completionCallbackCancelsUpstreamOnce() {
        SseDisconnectHandler handler = new SseDisconnectHandler();
        CapturingEmitter emitter = new CapturingEmitter();
        List<String> reasons = new ArrayList<>();
        SseStreamHandle handle = handle(reasons);
        handler.attach(emitter, () -> handle);

        emitter.completion.run();
        emitter.completion.run();

        assertThat(handle.isCancelled()).isTrue();
        assertThat(reasons).hasSize(1);
        assertThat(reasons.get(0)).contains("客户端关闭连接");
        assertThat(handler.cancellations()).isEqualTo(1);
    }

    @Test
    void timeoutAndErrorUseDistinctReasons() {
        SseDisconnectHandler handler = new SseDisconnectHandler();
        CapturingEmitter emitter = new CapturingEmitter();
        List<String> reasons = new ArrayList<>();
        SseStreamHandle handle = handle(reasons);
        handler.attach(emitter, () -> handle);

        emitter.timeout.run();
        emitter.error.accept(new IllegalStateException("boom"));

        assertThat(reasons).hasSize(1);
        assertThat(reasons.get(0)).contains("SSE 超时");
        assertThat(handler.cancellations()).isEqualTo(1);
    }

    @Test
    void missingHandleIsNotCounted() {
        SseDisconnectHandler handler = new SseDisconnectHandler();
        CapturingEmitter emitter = new CapturingEmitter();
        handler.attach(emitter, () -> null);

        emitter.completion.run();

        assertThat(handler.cancellations()).isZero();
    }

    @Test
    void finishedHandleIsNotCancelledAgain() {
        SseDisconnectHandler handler = new SseDisconnectHandler();
        CapturingEmitter emitter = new CapturingEmitter();
        SseStreamHandle handle = handle(new ArrayList<>());
        handle.complete("done", java.util.Map.of(), 1L);
        handler.attach(emitter, () -> handle);

        emitter.completion.run();

        assertThat(handler.cancellations()).isZero();
        assertThat(handle.isCancelled()).isFalse();
    }

    @Test
    void packetSinkIsNotRequired() {
        SseDisconnectHandler handler = new SseDisconnectHandler();
        assertThat(handler.cancel(() -> null, "noop")).isFalse();
        assertThat(handler.cancellations()).isZero();
    }
}
