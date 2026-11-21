package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamSink;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * P15 SseEmitter 输出端 SseEmitterSink
 * ----------------------------------------------------------------------------
 * 把标准报文写成规范 SSE 帧：{@code event:<event>} + {@code data:<json>}。
 * 写出失败（客户端已断开）抛 UncheckedIOException，由句柄捕获并等待断连回调统一取消，
 * 不在写线程里做业务决策。
 * ============================================================================
 */
public class SseEmitterSink implements SseStreamSink {

    private final SseEmitter emitter;

    private final AtomicLong sent = new AtomicLong();

    private final AtomicLong failed = new AtomicLong();

    /**
     * 构造输出端。
     *
     * @param emitter SSE 连接
     */
    public SseEmitterSink(SseEmitter emitter) {
        this.emitter = emitter;
    }

    @Override
    public void emit(SseStreamPacket packet) {
        if (packet == null) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name(packet.getEvent())
                    .data(packet.toMap(), MediaType.APPLICATION_JSON));
            sent.incrementAndGet();
        } catch (IOException | IllegalStateException ex) {
            failed.incrementAndGet();
            throw new UncheckedIOException("SSE 写出失败: " + ex.getMessage(),
                    ex instanceof IOException io ? io : new IOException(ex));
        }
    }

    /**
     * 已写出帧数。
     *
     * @return 帧数
     */
    public long sent() {
        return sent.get();
    }

    /**
     * 写出失败次数。
     *
     * @return 次数
     */
    public long failed() {
        return failed.get();
    }
}
