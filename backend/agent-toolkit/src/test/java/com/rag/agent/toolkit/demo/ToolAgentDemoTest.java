package com.rag.agent.toolkit.demo;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.obs.ToolCallRecorder;
import com.rag.agent.toolkit.registry.ToolRegistry;
import com.rag.agent.toolkit.tools.DateCalcTool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.GenericApplicationContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ToolAgentDemo 单测：Mock 桥接模型下的 function call 闭环与总开关降级（P11 门禁②⑤）。
 */
class ToolAgentDemoTest {

    private GenericApplicationContext context;

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void agentExecutesRegisteredToolThroughFunctionCall() {
        ToolRegistry registry = registryWithDateTool();
        ScriptedChatModel model = new ScriptedChatModel();
        model.replies.add(AiMessage.from(ToolExecutionRequest.builder()
                .id("call-1")
                .name("daysBetween")
                .arguments("{\"startDate\":\"2026-01-01\",\"endDate\":\"2026-01-31\"}")
                .build()));
        model.replies.add(AiMessage.from("相差 30 天"));

        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);

        ToolAgentDemo demo = new ToolAgentDemo(registry, new ToolProperties(), provider, new ToolCallRecorder(null));
        Map<String, Object> result = demo.chat("s1", "2026-01-01 到 2026-01-31 相差多少天？");

        assertThat(result).containsEntry("mode", "tool-agent").containsEntry("answer", "相差 30 天");
        assertThat(result).containsEntry("visibleTools", 1);
        assertThat(model.requests).hasSize(2);
        assertThat(model.requests.get(0).toolSpecifications()).extracting(s -> s.name())
                .containsExactly("daysBetween");
        List<ChatMessage> secondRound = model.requests.get(1).messages();
        assertThat(secondRound).anyMatch(m -> m instanceof ToolExecutionResultMessage);
        ToolExecutionResultMessage toolResult = secondRound.stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .findFirst().orElseThrow();
        assertThat(toolResult.text()).contains("\"days\":30");
    }

    @Test
    @SuppressWarnings("unchecked")
    void masterSwitchOffDegradesToPlainTextAnswer() {
        ToolRegistry registry = registryWithDateTool();
        ScriptedChatModel model = new ScriptedChatModel();
        model.replies.add(AiMessage.from("纯文本回答"));

        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);

        ToolProperties properties = new ToolProperties();
        properties.setEnabled(false);
        ToolAgentDemo demo = new ToolAgentDemo(registry, properties, provider, new ToolCallRecorder(null));
        Map<String, Object> result = demo.chat("s2", "你好");

        assertThat(result).containsEntry("mode", "plain").containsEntry("degraded", true)
                .containsEntry("answer", "纯文本回答").containsEntry("toolCalls", 0);
        assertThat(model.requests).hasSize(1);
        assertThat(model.requests.get(0).toolSpecifications()).isNullOrEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void noVisibleToolsAlsoDegradesToPlainText() {
        ToolProperties properties = new ToolProperties();
        ToolProperties.ToolConfig config = new ToolProperties.ToolConfig();
        config.setEnabled(false);
        properties.getTools().put("daysBetween", config);

        ToolRegistry registry = registryWithDateTool(properties);
        ScriptedChatModel model = new ScriptedChatModel();
        model.replies.add(AiMessage.from("无工具回答"));

        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);

        ToolAgentDemo demo = new ToolAgentDemo(registry, properties, provider, new ToolCallRecorder(null));
        Map<String, Object> result = demo.chat("s3", "你好");

        assertThat(result).containsEntry("mode", "plain").containsEntry("visibleTools", 0);
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void reportsNoModelWhenBridgeModelAbsent() {
        ToolRegistry registry = registryWithDateTool();
        ToolProperties properties = new ToolProperties();

        ToolAgentDemo demo = new ToolAgentDemo(registry, properties, null, new ToolCallRecorder(null));
        Map<String, Object> result = demo.chat("s4", "你好");

        assertThat(result).containsEntry("mode", "no-model");
        assertThat(demo.modelAvailable()).isFalse();
    }

    private ToolRegistry registryWithDateTool() {
        return registryWithDateTool(new ToolProperties());
    }

    /** 复用调用方传入的同一份 ToolProperties，避免注册中心与 Demo 读到不同配置。 */
    private ToolRegistry registryWithDateTool(ToolProperties properties) {
        context = new GenericApplicationContext();
        context.registerBean("dateCalcTool", DateCalcTool.class);
        context.refresh();
        ToolRegistry registry = new ToolRegistry(context, properties);
        registry.rescan();
        return registry;
    }

    /** 按脚本返回固定 AiMessage 的 Mock ChatModel（不依赖 Ollama）。 */
    static class ScriptedChatModel implements ChatModel {

        final Deque<AiMessage> replies = new ArrayDeque<>();

        final List<ChatRequest> requests = new ArrayList<>();

        @Override
        public ChatResponse doChat(ChatRequest request) {
            requests.add(request);
            AiMessage next = replies.isEmpty() ? AiMessage.from("done") : replies.pollFirst();
            return ChatResponse.builder().aiMessage(next).build();
        }
    }
}
