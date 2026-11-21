package com.rag.bridge.langchain4j.stream;

import com.rag.common.error.AiErrorCodeEnum;

import java.util.Map;

/**
 * ============================================================================
 * P15 流式生命周期监听 SseStreamListener
 * ----------------------------------------------------------------------------
 * 适配器只负责「协议与模型流」，审计/会话落库由上层（gateway）监听：
 *   onCompleted → 写 AI 消息 + 审计 STREAM_COMPLETED
 *   onCancelled → 不写 AI 消息 + 审计 STREAM_INTERRUPTED
 *   onFailed    → 不写 AI 消息 + 审计 STREAM_FAILED（携带 P14 code）
 *
 * 保证：每条流最多回调一次终态（适配器内部 CAS 去重）。
 * ============================================================================
 */
public interface SseStreamListener {

    /**
     * 流开始（meta 已下发）。
     *
     * @param handle 流句柄
     */
    default void onStarted(SseStreamHandle handle) {
    }

    /**
     * 正常结束。
     *
     * @param handle   流句柄
     * @param reply    累计全文
     * @param usage    token 用量（可空）
     * @param duration 总耗时（毫秒）
     */
    default void onCompleted(SseStreamHandle handle, String reply, Map<String, Object> usage, long duration) {
    }

    /**
     * 异常结束。
     *
     * @param handle 流句柄
     * @param code   P14 统一码
     * @param error  原始异常（可空）
     */
    default void onFailed(SseStreamHandle handle, AiErrorCodeEnum code, Throwable error) {
    }

    /**
     * 客户端断连/超时导致取消。
     *
     * @param handle 流句柄
     * @param reason 取消原因
     */
    default void onCancelled(SseStreamHandle handle, String reason) {
    }
}
