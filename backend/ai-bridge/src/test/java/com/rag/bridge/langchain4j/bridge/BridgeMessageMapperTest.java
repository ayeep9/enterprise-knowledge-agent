package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P10 门禁③：消息/参数映射正确性（文本透传、参数托管、上下文裁剪）。
 */
class BridgeMessageMapperTest {

    private final BridgeMessageMapper mapper = new BridgeMessageMapper();

    private BridgeProperties properties() {
        BridgeProperties properties = new BridgeProperties();
        properties.getModel().setName("qwen3-4b:latest");
        properties.getModel().setTemperature(0.2);
        properties.getModel().setTopP(0.9);
        properties.getModel().setMaxTokens(512);
        properties.getModel().setContextWindow(4096);
        return properties;
    }

    @Test
    void mapsAllMessageTypes() {
        List<ChatMessage> messages = List.of(
                SystemMessage.from("系统提示"),
                UserMessage.from("用户问题"),
                AiMessage.from("上一轮回答"),
                ToolExecutionResultMessage.from("call-1", "search", "工具结果"));
        List<Message> mapped = mapper.toSpringMessages(messages);

        assertEquals(4, mapped.size());
        assertEquals(org.springframework.ai.chat.messages.MessageType.SYSTEM, mapped.get(0).getMessageType());
        assertTrue(mapped.get(0).getText().contains("系统提示"));
        assertEquals(org.springframework.ai.chat.messages.MessageType.USER, mapped.get(1).getMessageType());
        assertTrue(mapped.get(2) instanceof AssistantMessage);
        assertTrue(mapped.get(3).getText().contains("[tool:search]"));
    }

    @Test
    void promptUsesManagedParametersByDefault() {
        Prompt prompt = mapper.toPrompt(
                ChatRequest.builder().messages(List.of(UserMessage.from("hi"))).build(),
                List.of(UserMessage.from("hi")), properties());

        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertEquals(0.2, options.getTemperature());
        assertEquals(0.9, options.getTopP());
        assertEquals(512, options.getMaxTokens());
        assertEquals("qwen3-4b:latest", options.getModel());
    }

    @Test
    void requestOverridesOnlyWhenPresent() {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(UserMessage.from("hi")))
                .temperature(0.85)
                .maxOutputTokens(64)
                .build();
        Prompt prompt = mapper.toPrompt(request, request.messages(), properties());
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertEquals(0.85, options.getTemperature());
        assertEquals(64, options.getMaxTokens());
        assertEquals(0.9, options.getTopP());
    }

    @Test
    void trimKeepsSystemMessageAndNewestTurns() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("s"));
        for (int i = 0; i < 6; i++) {
            messages.add(UserMessage.from("x".repeat(400)));
        }
        List<ChatMessage> trimmed = mapper.trimToContextWindow(messages, 700);

        assertTrue(trimmed.size() < messages.size());
        assertTrue(trimmed.get(0) instanceof SystemMessage);
        assertTrue(mapper.estimateTokens(trimmed) <= 700);
    }

    @Test
    void withinWindowKeepsSameInstance() {
        List<ChatMessage> messages = List.of(SystemMessage.from("s"), UserMessage.from("hi"));
        assertTrue(mapper.trimToContextWindow(messages, 4096) == messages);
    }

    @Test
    void emptyResponseTextIsSafe() {
        assertEquals("", mapper.text(null));
        assertEquals("", mapper.text(new org.springframework.ai.chat.model.ChatResponse(List.of())));
        assertNotNull(mapper.text(new org.springframework.ai.chat.model.ChatResponse(List.of())));
        assertFalse(mapper.text(new org.springframework.ai.chat.model.ChatResponse(List.of())).contains("null"));
    }
}
