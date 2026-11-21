package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import com.rag.bridge.langchain4j.stream.StreamCancellation;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P15 门禁③④：桥接流式透传顺序、Disposable 取消、取消后不再回调、熔断/降级路径可取消。
 */
class SpringAiToLangChain4jStreamingChatModelTest {

    private org.springframework.ai.chat.model.ChatModel delegate;
    private BridgeMessageMapper mapper;
    private BridgeCircuitBreaker breaker;
    private BridgeExceptionTranslator translator;
    private BridgeProperties properties;
    private SpringAiToLangChain4jStreamingChatModel model;

    @BeforeEach
    void setUp() {
        delegate = mock(org.springframework.ai.chat.model.ChatModel.class);
        mapper = mock(BridgeMessageMapper.class);
        breaker = mock(BridgeCircuitBreaker.class);
        translator = mock(BridgeExceptionTranslator.class);
        properties = new BridgeProperties();
        properties.getFallback().setEnabled(false);
        model = new SpringAiToLangChain4jStreamingChatModel(delegate, mapper, breaker, translator, properties);

        when(mapper.trimToContextWindow(any(), any(Integer.class))).thenReturn(List.of(UserMessage.from("hi")));
        when(mapper.toPrompt(any(), any(), any())).thenReturn(new Prompt("hi"));
    }

    private static ChatRequest request() {
        return ChatRequest.builder().messages(List.of(UserMessage.from("hi"))).build();
    }

    @Test
    void partialResponseOrderIsPreserved() {
        ChatResponse first = mock(ChatResponse.class);
        ChatResponse second = mock(ChatResponse.class);
        ChatResponse third = mock(ChatResponse.class);
        when(mapper.text(first)).thenReturn("你");
        when(mapper.text(second)).thenReturn("好");
        when(mapper.text(third)).thenReturn("！");
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(first, second, third));

        StreamingChatResponseHandler handler = mock(StreamingChatResponseHandler.class);
        model.doChat(request(), handler);

        InOrder order = inOrder(handler);
        order.verify(handler).onPartialResponse("你");
        order.verify(handler).onPartialResponse("好");
        order.verify(handler).onPartialResponse("！");
        order.verify(handler).onCompleteResponse(any(dev.langchain4j.model.chat.response.ChatResponse.class));
        verify(breaker).recordSuccess();
    }

    @Test
    void cancelDisposesUpstreamAndDropsLateCallbacks() {
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        when(delegate.stream(any(Prompt.class)))
                .thenReturn(Flux.<ChatResponse>never().doOnCancel(() -> upstreamCancelled.set(true)));

        StreamingChatResponseHandler handler = mock(StreamingChatResponseHandler.class);
        StreamCancellation cancellation = model.doChatCancelable(request(), handler);
        assertThat(cancellation.cancelled()).isFalse();

        cancellation.cancel();

        assertThat(upstreamCancelled).isTrue();
        assertThat(cancellation.cancelled()).isTrue();
        verify(handler, never()).onCompleteResponse(any());
        verify(handler, never()).onError(any());
    }

    @Test
    void newStreamWorksAfterPreviousStreamCancelled() {
        ChatResponse chunk = mock(ChatResponse.class);
        when(mapper.text(chunk)).thenReturn("第二次");
        when(delegate.stream(any(Prompt.class)))
                .thenReturn(Flux.<ChatResponse>never(), Flux.just(chunk));

        StreamCancellation first = model.doChatCancelable(request(), mock(StreamingChatResponseHandler.class));
        first.cancel();

        StreamingChatResponseHandler second = mock(StreamingChatResponseHandler.class);
        model.doChat(request(), second);

        // 回归：取消状态是「每次调用」隔离的，单例 Bean 不会被上一次断连永久毒化
        verify(second).onPartialResponse("第二次");
        verify(second).onCompleteResponse(any(dev.langchain4j.model.chat.response.ChatResponse.class));
    }

    @Test
    void errorAfterPartialIsTranslatedWithoutReplay() {
        ChatResponse chunk = mock(ChatResponse.class);
        when(mapper.text(chunk)).thenReturn("半句");
        RuntimeException boom = new IllegalStateException("boom");
        RuntimeException translated = new RuntimeException("translated");
        when(translator.translate(boom)).thenReturn(translated);
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(chunk), Flux.error(boom)));

        StreamingChatResponseHandler handler = mock(StreamingChatResponseHandler.class);
        model.doChat(request(), handler);

        verify(handler).onPartialResponse("半句");
        verify(handler).onError(translated);
        verify(handler, never()).onCompleteResponse(any());
        verify(breaker).recordFailure(boom);
    }

    @Test
    void errorBeforeAnyChunkFallsBackToNativeWhenEnabled() {
        properties.getFallback().setEnabled(true);
        RuntimeException boom = new IllegalStateException("down");
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.error(boom));
        ChatResponse nativeResponse = mock(ChatResponse.class);
        when(delegate.call(any(Prompt.class))).thenReturn(nativeResponse);
        when(mapper.text(nativeResponse)).thenReturn("降级全文");

        StreamingChatResponseHandler handler = mock(StreamingChatResponseHandler.class);
        model.doChat(request(), handler);

        verify(handler).onPartialResponse("降级全文");
        verify(handler).onCompleteResponse(any(dev.langchain4j.model.chat.response.ChatResponse.class));
        verify(handler, never()).onError(any());
    }

    @Test
    void defaultRequestParametersFollowBridgeProperties() {
        properties.getModel().setName("qwen3-8b");
        properties.getModel().setTemperature(0.3);
        properties.getModel().setTopP(0.9);
        properties.getModel().setMaxTokens(512);

        var parameters = model.defaultRequestParameters();

        assertThat(parameters.modelName()).isEqualTo("qwen3-8b");
        assertThat(parameters.temperature()).isEqualTo(0.3);
        assertThat(parameters.topP()).isEqualTo(0.9);
        assertThat(parameters.maxOutputTokens()).isEqualTo(512);
    }
}
