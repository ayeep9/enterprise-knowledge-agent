package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseStreamHandle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * ============================================================================
 * P15 客户端断连处理器 SseDisconnectHandler
 * ----------------------------------------------------------------------------
 * 监听 SseEmitter 的 onCompletion / onTimeout / onError：
 *   - 客户端主动关闭、网络断开、超时都会触发；
 *   - 统一调用 SseStreamHandle.cancel(reason) → 取消 Reactor 订阅 → 停止后台推理；
 *   - cancel 由句柄 CAS 保证幂等：正常完成后再触发的 onCompletion 不会误标中断。
 * ============================================================================
 */
public class SseDisconnectHandler {

    private static final Logger log = LoggerFactory.getLogger(SseDisconnectHandler.class);

    private final AtomicLong cancellations = new AtomicLong();

    /**
     * 绑定连接生命周期回调。
     *
     * @param emitter        SSE 连接
     * @param handleSupplier 流句柄提供者（模型可能在回调注册后才返回句柄）
     */
    public void attach(SseEmitter emitter, Supplier<SseStreamHandle> handleSupplier) {
        emitter.onCompletion(() -> cancel(handleSupplier, "客户端关闭连接"));
        emitter.onTimeout(() -> cancel(handleSupplier, "SSE 超时"));
        emitter.onError(error -> cancel(handleSupplier, "SSE 连接异常: "
                + (error == null ? "unknown" : error.getClass().getSimpleName())));
    }

    /**
     * 取消流（幂等）。
     *
     * @param handleSupplier 句柄提供者
     * @param reason         原因
     * @return true=本次真正取消
     */
    public boolean cancel(Supplier<SseStreamHandle> handleSupplier, String reason) {
        SseStreamHandle handle = handleSupplier == null ? null : handleSupplier.get();
        if (handle == null) {
            log.debug("[SseStream] 断连回调先于句柄创建 reason={}", reason);
            return false;
        }
        boolean cancelled = handle.cancel(reason);
        if (cancelled) {
            cancellations.incrementAndGet();
            log.info("[SseStream] 断连取消 streamId={} reason={}", handle.streamId(), reason);
        }
        return cancelled;
    }

    /**
     * 取消次数（运维观测）。
     *
     * @return 次数
     */
    public long cancellations() {
        return cancellations.get();
    }
}
