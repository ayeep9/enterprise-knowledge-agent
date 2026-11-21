package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

/**
 * ============================================================================
 * P10 桥接层消息/参数映射（LangChain4j ↔ Spring AI）
 * ----------------------------------------------------------------------------
 * 只做“格式翻译”，不含任何业务判断：
 *   - LangChain4j 消息（System/User/Ai/ToolExecutionResult）→ Spring AI Message；
 *   - Spring AI ChatResponse / 流式分片 → LangChain4j ChatResponse（文本 + token 用量）；
 *   - 模型参数（temperature / top_p / max_tokens / 上下文窗口）始终以 {@link BridgeProperties}
 *     为唯一事实来源，LangChain4j 侧请求里的覆盖值仅在非空时生效（Nacos 热刷新即时可见）。
 *
 * 已知边界：跨框架工具调用不做双向转换（P10 桥接只接管“生成环节”），
 * 工具结果按文本降级为 UserMessage，避免静默丢内容，同时不影响 LangChain4j 原生工具链。
 * ============================================================================
 */
public class BridgeMessageMapper {

    private static final Logger log = LoggerFactory.getLogger(BridgeMessageMapper.class);

    /** 上下文窗口估算：中文约 1 token/字，按 2 字符/token 保守折算。 */
    private static final int CHARS_PER_TOKEN = 2;

    // ------------------------------------------------------------------ 入参

    /**
     * 把 LangChain4j 请求翻译为 Spring AI Prompt（参数以 BridgeProperties 为准）。
     *
     * @param request    原始请求（读取调用方覆盖参数）
     * @param trimmed    已按上下文窗口裁剪的消息列表
     * @param properties 桥接层配置（Nacos 热刷新后的最新值）
     */
    public Prompt toPrompt(ChatRequest request, List<ChatMessage> trimmed, BridgeProperties properties) {
        BridgeProperties.Model model = properties.getModel();
        List<Message> messages = toSpringMessages(trimmed);

        Double temperature = request.temperature() != null ? request.temperature() : model.getTemperature();
        Double topP = request.topP() != null ? request.topP() : model.getTopP();
        Integer maxTokens = request.maxOutputTokens() != null ? request.maxOutputTokens() : model.getMaxTokens();
        String modelName = request.modelName() != null && !request.modelName().isBlank()
                ? request.modelName() : model.getName();

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(modelName)
                .temperature(temperature)
                .topP(topP)
                .maxTokens(maxTokens)
                .build();
        return new Prompt(messages, options);
    }

    /** LangChain4j 消息列表 → Spring AI 消息列表（未知类型按文本降级，不丢内容）。 */
    public List<Message> toSpringMessages(List<ChatMessage> messages) {
        List<Message> result = new ArrayList<>(messages.size());
        for (ChatMessage message : messages) {
            if (message instanceof SystemMessage systemMessage) {
                result.add(new org.springframework.ai.chat.messages.SystemMessage(systemMessage.text()));
            } else if (message instanceof UserMessage userMessage) {
                result.add(new org.springframework.ai.chat.messages.UserMessage(userMessage.singleText()));
            } else if (message instanceof AiMessage aiMessage) {
                result.add(new AssistantMessage(aiMessage.text() == null ? "" : aiMessage.text()));
            } else if (message instanceof ToolExecutionResultMessage toolResult) {
                // 不跨框架传递工具元数据：降级为普通用户消息，保留文本与来源标记
                result.add(new org.springframework.ai.chat.messages.UserMessage(
                        "[tool:" + toolResult.toolName() + "] " + toolResult.text()));
            } else {
                result.add(new org.springframework.ai.chat.messages.UserMessage(String.valueOf(message)));
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ 出参

    /** Spring AI 响应 → LangChain4j 响应（文本 + token 用量）。 */
    public dev.langchain4j.model.chat.response.ChatResponse toLangChain4j(
            org.springframework.ai.chat.model.ChatResponse raw, String fallbackModelName) {
        String text = text(raw);
        dev.langchain4j.model.chat.response.ChatResponse.Builder builder =
                dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(AiMessage.from(text == null ? "" : text))
                        .modelName(fallbackModelName);
        TokenUsage usage = tokenUsage(raw);
        if (usage != null) {
            builder.tokenUsage(usage);
        }
        return builder.build();
    }

    /** 取响应正文；空响应（例如仅 tool_calls）返回空串而不抛异常。 */
    public String text(org.springframework.ai.chat.model.ChatResponse raw) {
        if (raw == null || raw.getResult() == null || raw.getResult().getOutput() == null) {
            return "";
        }
        String text = raw.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    /** 取 token 用量；模型未返回 usage 时返回 null（LangChain4j 允许空 usage）。 */
    public TokenUsage tokenUsage(org.springframework.ai.chat.model.ChatResponse raw) {
        if (raw == null || raw.getMetadata() == null || raw.getMetadata().getUsage() == null) {
            return null;
        }
        Integer prompt = raw.getMetadata().getUsage().getPromptTokens();
        Integer completion = raw.getMetadata().getUsage().getCompletionTokens();
        if (prompt == null && completion == null) {
            return null;
        }
        if (prompt != null && completion != null) {
            return new TokenUsage(prompt, completion);
        }
        return prompt != null ? new TokenUsage(prompt) : new TokenUsage(0, completion);
    }

    // -------------------------------------------------------- 上下文窗口裁剪

    /**
     * 按上下文窗口裁剪最旧的非系统消息，保证 Prompt 不超窗口（系统消息始终保留）。
     * token 按字符数/2 估算，属于保守上限，不依赖具体分词器。
     */
    public List<ChatMessage> trimToContextWindow(List<ChatMessage> messages, int contextWindow) {
        int budget = Math.max(256, contextWindow);
        if (estimateTokens(messages) <= budget) {
            return messages;
        }
        LinkedList<ChatMessage> trimmed = new LinkedList<>(messages);
        int dropped = 0;
        while (trimmed.size() > 1 && estimateTokens(trimmed) > budget) {
            int index = firstDroppableIndex(trimmed);
            if (index < 0) {
                break;
            }
            trimmed.remove(index);
            dropped++;
        }
        log.info("[Bridge] 上下文窗口裁剪：{}->{} 条消息（丢弃最旧 {} 条，窗口={} tokens）",
                messages.size(), trimmed.size(), dropped, budget);
        return trimmed;
    }

    /** 估算 token：字符数 / 2，每条消息至少 1。 */
    public int estimateTokens(List<ChatMessage> messages) {
        int total = 0;
        for (ChatMessage message : messages) {
            total += Math.max(1, textOf(message).length() / CHARS_PER_TOKEN);
        }
        return total;
    }

    private int firstDroppableIndex(List<ChatMessage> messages) {
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof SystemMessage)) {
                return i;
            }
        }
        return -1;
    }

    private String textOf(ChatMessage message) {
        if (message instanceof SystemMessage systemMessage) {
            return systemMessage.text();
        }
        if (message instanceof UserMessage userMessage) {
            return userMessage.singleText();
        }
        if (message instanceof AiMessage aiMessage) {
            return aiMessage.text() == null ? "" : aiMessage.text();
        }
        if (message instanceof ToolExecutionResultMessage toolResult) {
            return toolResult.text() == null ? "" : toolResult.text();
        }
        return String.valueOf(message);
    }
}
