package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P10 门禁④⑤：流式桥接分片透传（顺序/内容一致、不丢片）+ 异常降级。
 */
class SpringAiToLangChain4jStreamingChatModelTest {

    private BridgeProperties properties;
    private SpringAiToLangChain4jStreamingChatModel model;
    private org.springframework.ai.chat.model.ChatModel delegate;

    @BeforeEach
    void setUp() {
        properties = new BridgeProperties();
        properties.getModel().setContextWindow(4096);
        delegate = mock(org.springframework.ai.chat.model.ChatModel.class);
        model = new SpringAiToLangChain4jStreamingChatModel(delegate, new BridgeMessageMapper(),
                new BridgeCircuitBreaker(properties), new BridgeExceptionTranslator(properties), properties);
    }

    private static org.springframework.ai.chat.model.ChatResponse chunk(String text) {
        return new org.springframework.ai.chat.model.ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static org.springframework.ai.chat.model.ChatResponse full(String text, Integer in, Integer out) {
        return new org.springframework.ai.chat.model.ChatResponse(
                List.of(new Generation(new AssistantMessage(text))),
                org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                        .usage(new org.springframework.ai.chat.metadata.DefaultUsage(in, out))
                        .build());
    }

    /** 采集回调：分片顺序、完整响应、错误。 */
    private static final class Collector implements StreamingChatResponseHandler {
        final List<String> partials = new ArrayList<>();
        ChatResponse complete;
        Throwable error;

        @Override
        public void onPartialResponse(String partialResponse) {
            partials.add(partialResponse);
        }

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            this.complete = completeResponse;
        }

        @Override
        public void onError(Throwable error) {
            this.error = error;
        }
    }

    private Collector stream() {
        Collector collector = new Collector();
        model.chat(List.of(UserMessage.from("讲个故事")), collector);
        return collector;
    }

    @Test
    void relaysPartialsInOrderWithoutLoss() {
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("从前"), chunk("有座山"), chunk("。")));

        Collector collector = stream();

        assertEquals(List.of("从前", "有座山", "。"), collector.partials);
        assertEquals("从前有座山。", collector.complete.aiMessage().text());
        assertNull(collector.error);
    }

    @Test
    void skipsEmptyChunksButKeepsOrder() {
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("A"), chunk(""), chunk("B")));

        Collector collector = stream();

        assertEquals(List.of("A", "B"), collector.partials);
        assertEquals("AB", collector.complete.aiMessage().text());
    }

    @Test
    void errorBeforeAnyPartialFallsBackToNative() {
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.error(new RuntimeException("stream down")));
        when(delegate.call(any(Prompt.class))).thenReturn(full("兜底答案", 2, 2));

        Collector collector = stream();

        assertNull(collector.error);
        assertNotNull(collector.complete);
        assertEquals(List.of("兜底答案"), collector.partials);
        assertEquals("兜底答案", collector.complete.aiMessage().text());
    }

    @Test
    void errorAfterPartialsDoesNotReplay() {
        when(delegate.stream(any(Prompt.class)))
                .thenReturn(Flux.concat(Flux.just(chunk("部分")), Flux.error(new RuntimeException("mid-stream down"))));

        Collector collector = stream();

        assertEquals(List.of("部分"), collector.partials);
        assertNull(collector.complete);
        assertTrue(collector.error instanceof LangChain4jException);
    }

    @Test
    void errorBeforeAnyPartialPropagatesWhenFallbackDisabled() {
        properties.getFallback().setEnabled(false);
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.error(new RuntimeException("stream down")));

        Collector collector = stream();

        assertTrue(collector.partials.isEmpty());
        assertTrue(collector.error instanceof LangChain4jException);
        assertEquals("stream down", collector.error.getCause().getMessage());
    }

    @Test
    void requestLevelParametersAreApplied() {
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("ok")));

        Collector collector = new Collector();
        model.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from("hi")))
                .temperature(0.6)
                .build(), collector);

        assertEquals("ok", collector.complete.aiMessage().text());
    }
}
