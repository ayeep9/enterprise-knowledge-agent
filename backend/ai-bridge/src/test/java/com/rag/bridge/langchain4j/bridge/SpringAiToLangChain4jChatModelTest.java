package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.retry.NonTransientAiException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P10 门禁③⑤：非流式桥接（文本透传 / token 用量 / 异常包装 / 降级 / 熔断 / 参数随配置变更）。
 */
class SpringAiToLangChain4jChatModelTest {

    private BridgeProperties properties;
    private SpringAiToLangChain4jChatModel model;
    private org.springframework.ai.chat.model.ChatModel delegate;
    private BridgeCircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        properties = new BridgeProperties();
        properties.getModel().setName("qwen3-4b:latest");
        properties.getModel().setTemperature(0.2);
        properties.getModel().setTopP(0.9);
        properties.getModel().setMaxTokens(512);
        properties.getModel().setContextWindow(4096);
        delegate = mock(org.springframework.ai.chat.model.ChatModel.class);
        breaker = new BridgeCircuitBreaker(properties);
        model = new SpringAiToLangChain4jChatModel(delegate, new BridgeMessageMapper(), breaker,
                new BridgeExceptionTranslator(properties), properties);
    }

    private static org.springframework.ai.chat.model.ChatResponse chatResponse(String text, Integer in, Integer out) {
        return new org.springframework.ai.chat.model.ChatResponse(
                List.of(new Generation(new AssistantMessage(text))),
                org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                        .usage(new org.springframework.ai.chat.metadata.DefaultUsage(in, out))
                        .build());
    }

    private ChatResponse chat(String question) {
        return model.chat(List.of(UserMessage.from(question)));
    }

    @Test
    void passesThroughTextAndUsage() {
        when(delegate.call(any(Prompt.class))).thenReturn(chatResponse("你好，欢迎使用", 10, 5));

        ChatResponse result = chat("hi");

        assertEquals("你好，欢迎使用", result.aiMessage().text());
        assertEquals(10, result.tokenUsage().inputTokenCount());
        assertEquals(5, result.tokenUsage().outputTokenCount());
        verify(delegate, times(1)).call(any(Prompt.class));
    }

    @Test
    void wrapsExceptionWhenFallbackDisabled() {
        properties.getFallback().setEnabled(false);
        when(delegate.call(any(Prompt.class))).thenThrow(new NonTransientAiException("400 invalid api key"));

        assertThrows(InvalidRequestException.class, () -> chat("hi"));
    }

    @Test
    void fallsBackToNativeGenerationWhenFallbackEnabled() {
        when(delegate.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("connection reset"))
                .thenReturn(chatResponse("兜底答案", 1, 1));

        ChatResponse result = chat("hi");

        assertEquals("兜底答案", result.aiMessage().text());
        verify(delegate, times(2)).call(any(Prompt.class));
        assertEquals(0, breaker.consecutiveFailures());
    }

    @Test
    void breakerOpenSkipsBridgeButStillAnswers() {
        properties.getFallback().setEnabled(false);
        properties.getFallback().setFailureThreshold(1);
        when(delegate.call(any(Prompt.class))).thenThrow(new RuntimeException("boom"));
        assertThrows(LangChain4jException.class, () -> chat("hi"));
        assertTrue(breaker.isOpenRaw());

        when(delegate.call(any(Prompt.class))).thenReturn(chatResponse("熔断后原生答案", 0, 0));
        assertEquals("熔断后原生答案", chat("hi").aiMessage().text());
        assertFalse(breaker.isOpenRaw());
    }

    @Test
    void defaultParametersFollowPropertiesAtCallTime() {
        ChatRequestParameters parameters = model.defaultRequestParameters();
        assertEquals("qwen3-4b:latest", parameters.modelName());
        assertEquals(0.2, parameters.temperature());
        assertEquals(0.9, parameters.topP());
        assertEquals(512, parameters.maxOutputTokens());

        properties.getModel().setTemperature(0.75);
        properties.getModel().setMaxTokens(128);
        ChatRequestParameters refreshed = model.defaultRequestParameters();
        assertEquals(0.75, refreshed.temperature());
        assertEquals(128, refreshed.maxOutputTokens());
    }

    @Test
    void trimsMessagesBeforeCallingDelegate() {
        properties.getModel().setContextWindow(700);
        String huge = "x".repeat(600);
        StringBuilder question = new StringBuilder("问题：");
        for (int i = 0; i < 4; i++) {
            question.append(huge);
        }
        when(delegate.call(any(Prompt.class))).thenReturn(chatResponse("ok", 0, 0));

        model.chat(List.of(
                dev.langchain4j.data.message.SystemMessage.from("系统提示"),
                UserMessage.from(huge),
                dev.langchain4j.data.message.AiMessage.from(huge),
                UserMessage.from(question.toString())));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(delegate).call(captor.capture());
        assertTrue(captor.getValue().getInstructions().size() < 4);
        assertTrue(captor.getValue().getInstructions().get(0).getText().contains("系统提示"));
    }

    @Test
    void requestLevelParametersOverrideManagedDefaults() {
        when(delegate.call(any(Prompt.class))).thenReturn(chatResponse("ok", 0, 0));
        model.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from("hi")))
                .temperature(0.95)
                .maxOutputTokens(32)
                .build());

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(delegate).call(captor.capture());
        org.springframework.ai.openai.OpenAiChatOptions options =
                (org.springframework.ai.openai.OpenAiChatOptions) captor.getValue().getOptions();
        assertEquals(0.95, options.getTemperature());
        assertEquals(32, options.getMaxTokens());
    }
}
