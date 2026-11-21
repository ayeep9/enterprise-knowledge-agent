package com.rag.bridge.langchain4j.stream;

/**
 * ============================================================================
 * P15 SSE 输出端 SseStreamSink
 * ----------------------------------------------------------------------------
 * 适配器只依赖本接口，不直接依赖 SseEmitter：单测可用内存 List 收集报文，
 * 生产由 gateway 的 SseEmitterSink 写 HTTP 响应。实现方抛 RuntimeException 时，
 * 适配器记录告警并交给断连处理器取消底层推理。
 * ============================================================================
 */
@FunctionalInterface
public interface SseStreamSink {

    /**
     * 输出一个标准报文。
     *
     * @param packet 报文
     */
    void emit(SseStreamPacket packet);
}
