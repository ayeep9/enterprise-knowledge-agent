package com.rag.bridge.langchain4j.stream;

import com.rag.common.error.AiErrorCodeEnum;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P15 门禁①④⑤：事件顺序、分片不丢不乱、error 统一码、断连取消、工具事件开关。
 */
class SseAgentStreamAdapterTest {

    private static SseStreamRequest request() {
        return new SseStreamRequest("trace-1", 7L, List.of(UserMessage.from("你好")), Map.of("model", "mock"));
    }

    private static StreamProperties properties(int chunkSize, boolean throttle, boolean toolEvents) {
        StreamProperties properties = new StreamProperties();
        properties.setChunkSize(chunkSize);
        properties.setMinIntervalMs(0);
        properties.setThrottleEnabled(throttle);
        properties.setToolEventsEnabled(toolEvents);
        return properties;
    }

    @Test
    void normalStreamEmitsMetaChunksThenCompletionInOrder() {
        StreamProperties properties = properties(10, false, true);
        SseAgentStreamAdapter adapter = new SseAgentStreamAdapter(properties);
        List<SseStreamPacket> packets = new ArrayList<>();
        AtomicReference<String> completed = new AtomicReference<>();

        StreamingChatModel model = new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                handler.onPartialResponse("你");
                handler.onPartialResponse("好");
                handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("你好")).build());
            }
        };
        SseStreamHandle handle = adapter.start(request(), model, new SseStreamListener() {
            @Override
            public void onCompleted(SseStreamHandle h, String reply, Map<String, Object> usage, long duration) {
                completed.set(reply);
            }
        }, packets::add);

        assertThat(packets).extracting(SseStreamPacket::getEvent)
                .containsExactly("meta", "chunk", "chunk", "completion");
        assertThat(packets).extracting(SseStreamPacket::getSeq).containsExactly(1L, 2L, 3L, 4L);
        assertThat(packets.get(1).getData().get("text")).isEqualTo("你");
        assertThat(packets.get(2).getData().get("text")).isEqualTo("好");
        assertThat(packets.get(3).getData().get("reply")).isEqualTo("你好");
        assertThat(completed.get()).isEqualTo("你好");
        assertThat(handle.isFinished()).isTrue();
        assertThat(adapter.status().get("completed")).isEqualTo(1L);
        assertThat(adapter.status().get("chunks")).isEqualTo(2L);
    }

    @Test
    void throttleMergesShortDeltasIntoConfiguredChunks() {
        StreamProperties properties = properties(3, true, false);
        properties.setMinIntervalMs(60_000);
        SseAgentStreamAdapter adapter = new SseAgentStreamAdapter(properties);
        List<SseStreamPacket> packets = new ArrayList<>();
        StreamingChatModel model = new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                handler.onPartialResponse("a");
                handler.onPartialResponse("b");
                handler.onPartialResponse("c");
                handler.onPartialResponse("d");
                handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("abcd")).build());
            }
        };
        adapter.start(request(), model, new SseStreamListener() { }, packets::add);

        List<Object> texts = packets.stream().filter(p -> "chunk".equals(p.getEvent()))
                .map(p -> p.getData().get("text")).toList();
        assertThat(texts).containsExactly("abc", "d");
        assertThat(packets.get(packets.size() - 1).getEvent()).isEqualTo("completion");
    }

    @Test
    void modelErrorEmitsUnifiedErrorCodeAndNotifiesListener() {
        SseAgentStreamAdapter adapter = new SseAgentStreamAdapter(properties(10, false, false));
        List<SseStreamPacket> packets = new ArrayList<>();
        AtomicReference<AiErrorCodeEnum> failed = new AtomicReference<>();

        StreamingChatModel model = new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                handler.onError(new IllegalStateException("model down"));
            }
        };
        adapter.start(request(), model, new SseStreamListener() {
            @Override
            public void onFailed(SseStreamHandle h, AiErrorCodeEnum code, Throwable error) {
                failed.set(code);
            }
        }, packets::add);

        assertThat(packets.get(packets.size() - 1).getEvent()).isEqualTo("error");
        SseStreamPacket error = packets.get(packets.size() - 1);
        assertThat(error.getCode()).isEqualTo(failed.get().getCode());
        assertThat(error.getType()).isEqualTo(failed.get().getType());
        assertThat(error.getData()).containsKey("category");
    }

    @Test
    void cancelStopsFurtherCallbacksAndNotifiesOnce() {
        SseAgentStreamAdapter adapter = new SseAgentStreamAdapter(properties(10, false, false));
        List<SseStreamPacket> packets = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        AtomicReference<StreamingChatResponseHandler> handlerRef = new AtomicReference<>();
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);

        StreamingChatModel model = new CancelableStreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                handlerRef.set(handler);
            }

            @Override
            public StreamCancellation doChatCancelable(ChatRequest chatRequest,
                                                       StreamingChatResponseHandler handler) {
                handlerRef.set(handler);
                return new StreamCancellation() {
                    @Override
                    public void cancel() {
                        upstreamCancelled.set(true);
                    }

                    @Override
                    public boolean cancelled() {
                        return upstreamCancelled.get();
                    }
                };
            }
        };
        SseStreamHandle handle = adapter.start(request(), model, new SseStreamListener() {
            @Override
            public void onCancelled(SseStreamHandle h, String reason) {
                reasons.add(reason);
            }
        }, packets::add);

        int before = packets.size();
        assertThat(handle.cancel("客户端断开")).isTrue();
        assertThat(upstreamCancelled).isTrue();
        assertThat(handle.isCancelled()).isTrue();
        assertThat(reasons).containsExactly("客户端断开");
        assertThat(handle.cancel("重复取消")).isFalse();
        assertThat(reasons).hasSize(1);

        handlerRef.get().onPartialResponse("迟到的分片");
        handlerRef.get().onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("x")).build());
        assertThat(packets).hasSize(before);
        assertThat(adapter.status().get("completed")).isEqualTo(0L);
    }

    @Test
    void toolEventsFollowSwitch() {
        SseAgentStreamAdapter adapter = new SseAgentStreamAdapter(properties(10, false, true));
        List<SseStreamPacket> packets = new ArrayList<>();
        SseStreamHandle handle = adapter.start(request(), new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
            }
        }, new SseStreamListener() { }, packets::add);
        // 流已终态，工具事件不再追加（真实链路工具事件发生在 completion 之前）
        assertThat(handle.toolCall("daysBetween", Map.of("a", 1))).isNull();

        SseStreamHandle live = new SseStreamHandle("s1", "t1", 1L, packets::add, new SseStreamListener() { },
                true, System.currentTimeMillis());
        String callId = live.toolCall("daysBetween", Map.of("startDate", "2026-03-01"));
        live.toolResult("daysBetween", callId, "{\"days\":30}", 12L);
        assertThat(packets).extracting(SseStreamPacket::getEvent).contains("tool_call", "tool_result");
        assertThat(packets.get(packets.size() - 1).getData().get("latencyMs")).isEqualTo(12L);
    }

    @Test
    void missingModelEmitsModelUnavailableError() {
        SseAgentStreamAdapter adapter = new SseAgentStreamAdapter(properties(10, false, false));
        List<SseStreamPacket> packets = new ArrayList<>();
        adapter.start(request(), null, new SseStreamListener() { }, packets::add);

        assertThat(packets).extracting(SseStreamPacket::getEvent).containsExactly("meta", "error");
        assertThat(packets.get(1).getCode()).isEqualTo(AiErrorCodeEnum.MODEL_UNAVAILABLE.getCode());
    }

    @Test
    void errorClassificationUnwrapsBridgeCauseChain() {
        RuntimeException wrapped = new dev.langchain4j.exception.LangChain4jException("模型调用失败",
                new java.util.concurrent.TimeoutException("read timeout"));
        assertThat(SseAgentStreamAdapter.classifyStreamError(wrapped)).isEqualTo(AiErrorCodeEnum.MODEL_TIMEOUT);
        assertThat(SseAgentStreamAdapter.classifyStreamError(new IllegalStateException("boom")))
                .isEqualTo(AiErrorCodeEnum.MODEL_UNKNOWN);

        // WebClientResponseException$InternalServerError 的 SimpleName 不含 WebClientResponse，P14 码表会漏判；
        // 流式分类器按全限定类名 + 状态码兜底映射到 6105。
        RuntimeException http500 = new dev.langchain4j.exception.LangChain4jException("模型调用失败",
                org.springframework.web.reactive.function.client.WebClientResponseException.create(
                        500, "Internal Server Error", null, null, null));
        assertThat(SseAgentStreamAdapter.classifyStreamError(http500)).isEqualTo(AiErrorCodeEnum.MODEL_UNAVAILABLE);
    }
}

