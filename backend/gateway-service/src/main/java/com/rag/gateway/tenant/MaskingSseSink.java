package com.rag.gateway.tenant;

import com.rag.bridge.langchain4j.stream.SseStreamEvent;
import com.rag.bridge.langchain4j.stream.SseStreamPacket;
import com.rag.bridge.langchain4j.stream.SseStreamSink;

import java.util.Map;

/**
 * ============================================================================
 * SSE 脱敏装饰器（P30）MaskingSseSink
 * ----------------------------------------------------------------------------
 * 与 P5-C 逐 token 真流式兼容的“边界安全”掩码：
 *  1) 普通文本逐 chunk 实时下发，不改变流式体验；
 *  2) 手机号/身份证/银行卡/邮箱可能被 token 切成多段（如 "138"+"1234"+"5678"），
 *     直接逐 chunk 正则匹配会漏掩，因此委托 {@link StreamingMaskSupport} 扣留可疑
 *     尾部，等出现边界字符再整体掩码下发；
 *  3) completion 事件的 reply 是全文，按整串掩码，保证兜底不漏；
 *  4) 租户脱敏关闭（Nacos rag.tenant.desensitize.*）时原样透传。
 *
 * 约束：一个流一个实例（AgentStreamService 每次请求 new），实例内维护扣留缓冲。
 * ============================================================================
 */
public class MaskingSseSink implements SseStreamSink {

    private final SseStreamSink delegate;

    /** 流式脱敏缓冲（P30 抽取为共用组件，ChatController/RemoteChatStreamClient 复用）。 */
    private final StreamingMaskSupport support = new StreamingMaskSupport();

    /**
     * 构造。
     *
     * @param delegate 下游 sink
     */
    public MaskingSseSink(SseStreamSink delegate) {
        this.delegate = delegate;
    }

    @Override
    public void emit(SseStreamPacket packet) {
        String event = packet.getEvent();
        if (SseStreamEvent.CHUNK.eventName().equals(event)) {
            emitChunk(packet);
            return;
        }
        if (SseStreamEvent.COMPLETION.eventName().equals(event)) {
            flushTail(packet);
            delegate.emit(packet.mapTexts(support::maskText));
            return;
        }
        delegate.emit(packet.mapTexts(support::maskText));
    }

    /** 增量正文：扣留尾部疑似敏感前缀，其余掩码后下发。 */
    private void emitChunk(SseStreamPacket packet) {
        Object value = packet.getData().get("text");
        if (!(value instanceof String text) || text.isEmpty()) {
            delegate.emit(packet.mapTexts(support::maskText));
            return;
        }
        String masked = support.accept(text);
        if (masked.isEmpty()) {
            return;
        }
        delegate.emit(SseStreamPacket.of(SseStreamEvent.CHUNK, packet.getTraceId(), packet.getSessionId(),
                packet.getSeq(), chunkData(packet, masked)));
    }

    /** 流结束/关闭脱敏时，把扣留的尾巴掩码后补发一个 chunk。 */
    private void flushTail(SseStreamPacket packet) {
        String masked = support.flush();
        if (masked.isEmpty()) {
            return;
        }
        delegate.emit(SseStreamPacket.of(SseStreamEvent.CHUNK, packet.getTraceId(), packet.getSessionId(),
                packet.getSeq(), chunkData(packet, masked)));
    }

    /** 尾部连续“敏感信息字符”长度（保留给单测的稳定入口，实现已下沉到共用组件）。 */
    static int holdTailLength(CharSequence text) {
        return StreamingMaskSupport.holdTailLength(text);
    }

    /** 保留原 chunk 的 index 字段（前端按序号去重/排序）。 */
    private static Map<String, Object> chunkData(SseStreamPacket packet, String text) {
        java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("text", text);
        Object index = packet.getData().get("index");
        if (index != null) {
            data.put("index", index);
        }
        return data;
    }
}
