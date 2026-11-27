package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseStreamEvent;
import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamSink;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * P32 活跃 SSE 会话注册表 GracefulSseRegistry
 * ----------------------------------------------------------------------------
 * 记录每个未完成 SSE 连接的 emitter/traceId/sessionId/最后序号：
 *   - 正常完成、超时、异常、客户端断开时自动注销；
 *   - 优雅停机时置 draining=true（AgentStreamService 拒绝新流），并逐连接
 *     推送 completion(finishReason=server_shutdown) 后 complete，前端可感知服务端关闭；
 *   - 只在内存保存引用，不参与业务逻辑。
 * ============================================================================
 */
@Slf4j
@Component
public class GracefulSseRegistry {

    private final Map<SseEmitter, ActiveStream> streams = new ConcurrentHashMap<>();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicLong totalOpened = new AtomicLong();
    private final AtomicLong totalDrained = new AtomicLong();

    /**
     * 注册连接并返回带序号跟踪的输出端。
     *
     * @param traceId   链路 ID
     * @param sessionId 会话 ID
     * @param userId    用户 ID
     * @param emitter   SSE 连接
     * @param delegate  下游输出端（脱敏/调试装饰后的 sink）
     * @return 包一层序号跟踪的 sink
     */
    public SseStreamSink register(String traceId, Long sessionId, String userId, SseEmitter emitter,
                                  SseStreamSink delegate) {
        ActiveStream stream = new ActiveStream(traceId, sessionId, userId, emitter);
        streams.put(emitter, stream);
        totalOpened.incrementAndGet();
        emitter.onCompletion(() -> remove(emitter, "completed"));
        emitter.onTimeout(() -> remove(emitter, "timeout"));
        emitter.onError(error -> remove(emitter, "error"));
        return packet -> {
            stream.lastSeq.set(Math.max(stream.lastSeq.get(), packet.getSeq()));
            delegate.emit(packet);
        };
    }

    /**
     * 即将停机：置 draining 标记，阻止新 SSE 建立。
     *
     * @return 当前活跃连接数
     */
    public int beginShutdown() {
        draining.set(true);
        return streams.size();
    }

    /**
     * 是否正在停机（新请求应被拒绝）。
     *
     * @return true=停机中
     */
    public boolean isDraining() {
        return draining.get();
    }

    /**
     * 向所有活跃连接推送 close 帧并完成连接。
     *
     * @param closeTimeoutMs 单连接推送超时（毫秒，仅用于日志计时）
     * @return 实际推送连接数
     */
    public int drain(long closeTimeoutMs) {
        List<ActiveStream> snapshot = new ArrayList<>(streams.values());
        int closed = 0;
        for (ActiveStream stream : snapshot) {
            long start = System.nanoTime();
            try {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("reply", "");
                data.put("chars", 0);
                data.put("durationMs", 0);
                data.put("finishReason", "server_shutdown");
                data.put("message", "服务端优雅停机，连接已关闭");
                SseStreamPacket packet = SseStreamPacket.of(SseStreamEvent.COMPLETION, stream.traceId,
                        stream.sessionId, stream.lastSeq.get() + 1, data);
                new SseEmitterSink(stream.emitter).emit(packet);
                stream.emitter.complete();
                closed++;
                log.info("[deploy] SSE 停机 close 帧已推送 traceId={} session={} costMs={}", stream.traceId,
                        stream.sessionId, (System.nanoTime() - start) / 1_000_000L);
            } catch (RuntimeException ex) {
                log.warn("[deploy] SSE 停机 close 帧推送失败 traceId={} err={}", stream.traceId, ex.getMessage());
                try {
                    stream.emitter.completeWithError(ex);
                } catch (RuntimeException ignore) {
                    log.debug("[deploy] emitter completeWithError 忽略: {}", ignore.getMessage());
                }
            } finally {
                streams.remove(stream.emitter);
            }
        }
        totalDrained.addAndGet(closed);
        return closed;
    }

    /**
     * 当前活跃连接数。
     *
     * @return 数量
     */
    public int activeCount() {
        return streams.size();
    }

    /**
     * 运行态快照。
     *
     * @return {draining,active,opened,drained}
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("draining", draining.get());
        map.put("active", streams.size());
        map.put("opened", totalOpened.get());
        map.put("drained", totalDrained.get());
        return map;
    }

    private void remove(SseEmitter emitter, String reason) {
        ActiveStream removed = streams.remove(emitter);
        if (removed != null) {
            log.debug("[deploy] SSE 注销 traceId={} reason={}", removed.traceId, reason);
        }
    }

    private static final class ActiveStream {
        private final String traceId;
        private final Long sessionId;
        private final String userId;
        private final SseEmitter emitter;
        private final AtomicLong lastSeq = new AtomicLong(0L);

        private ActiveStream(String traceId, Long sessionId, String userId, SseEmitter emitter) {
            this.traceId = traceId;
            this.sessionId = sessionId;
            this.userId = userId;
            this.emitter = emitter;
        }
    }
}
