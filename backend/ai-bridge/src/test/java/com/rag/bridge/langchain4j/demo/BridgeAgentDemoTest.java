package com.rag.bridge.langchain4j.demo;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P10 交付物 5：Agent 示例链（System Prompt 注入检索片段 + ChatMemory 多轮累积）。
 */
class BridgeAgentDemoTest {

    /** 不依赖 Ollama 的桩模型（门禁⑦：单测仅用 Mock/桩）。 */
    private static final class StubChatModel implements ChatModel {
        final List<List<ChatMessage>> requests = new ArrayList<>();
        String reply = "示例答案";

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            requests.add(List.copyOf(chatRequest.messages()));
            return ChatResponse.builder().aiMessage(AiMessage.from(reply)).build();
        }
    }

    private static BridgeProperties properties() {
        BridgeProperties properties = new BridgeProperties();
        properties.getDemo().setMaxContextChars(2000);
        properties.getDemo().setMaxMemoryMessages(10);
        return properties;
    }

    @Test
    void injectsRetrievalChunksIntoSystemPrompt() {
        StubChatModel stub = new StubChatModel();
        BridgeAgentDemo demo = new BridgeAgentDemo(stub, properties());

        BridgeAgentDemo.DemoAnswer answer = demo.answer("s1", "年假多少天？", List.of("员工手册: 年假 5 天", "员工手册: 满一年 10 天"));

        assertEquals("s1", answer.sessionId());
        assertEquals(2, answer.chunkCount());
        assertTrue(answer.contextChars() > 0);
        assertEquals("示例答案", answer.answer());

        List<ChatMessage> firstRequest = stub.requests.get(0);
        assertTrue(firstRequest.get(0) instanceof SystemMessage);
        String system = ((SystemMessage) firstRequest.get(0)).text();
        assertTrue(system.contains("\n\n【检索片段】\n"));
        assertTrue(system.contains("年假 5 天"));
        assertTrue(system.contains("满一年 10 天"));
    }

    @Test
    void accumulatesConversationMemoryAcrossTurns() {
        StubChatModel stub = new StubChatModel();
        BridgeAgentDemo demo = new BridgeAgentDemo(stub, properties());

        demo.answer("s1", "第一问", List.of("片段A"));
        demo.answer("s1", "第二问", List.of("片段A"));

        List<ChatMessage> secondRequest = stub.requests.get(1);
        assertEquals(4, secondRequest.size());
        assertTrue(secondRequest.get(1).toString().contains("第一问")
                || ((dev.langchain4j.data.message.UserMessage) secondRequest.get(1)).singleText().contains("第一问"));
        assertEquals(1, demo.sessionCount());

        demo.answer("s2", "另一个会话", List.of());
        assertEquals(2, demo.sessionCount());
        String secondSystem = ((SystemMessage) stub.requests.get(2).get(0)).text();
        assertFalse(secondSystem.contains("\n\n【检索片段】\n"));
        assertFalse(secondSystem.contains("片段A"));
    }

    @Test
    void truncatesContextByLimit() {
        StubChatModel stub = new StubChatModel();
        BridgeProperties properties = properties();
        properties.getDemo().setMaxContextChars(10);
        BridgeAgentDemo demo = new BridgeAgentDemo(stub, properties);

        BridgeAgentDemo.DemoAnswer answer = demo.answer("s1", "问", List.of("0123456789ABCDEF", "第二段"));

        assertEquals(10, answer.contextChars());
    }

    @Test
    void clearMemoriesResetsSessions() {
        BridgeAgentDemo demo = new BridgeAgentDemo(new StubChatModel(), properties());
        demo.answer("s1", "问", List.of());
        assertEquals(1, demo.sessionCount());
        demo.clearMemories();
        assertEquals(0, demo.sessionCount());
    }
}
