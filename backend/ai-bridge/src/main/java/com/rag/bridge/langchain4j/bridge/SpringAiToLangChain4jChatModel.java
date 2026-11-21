package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

/**
 * ============================================================================
 * P10 桥接适配器（非流式）：Spring AI ChatModel → LangChain4j ChatModel
 * ----------------------------------------------------------------------------
 * 调用链：
 *   LangChain4j 业务（AiServices / Agent / RAG 链）
 *     → 本适配器 doChat（裁剪上下文 → 翻译请求 → 熔断判定）
 *       → Spring AI OpenAiChatModel.call（底层模型接入 / 参数托管 / 超时重试）
 *         → 翻译回 LangChain4j ChatResponse（文本 + token 用量）
 *
 * 可回退：
 *   ai.bridge.enabled=false          → 本 Bean 不加载，业务直接用 Spring AI；
 *   ai.bridge.fallback.enabled=true  → 桥接异常自动降级回原生 Spring AI 生成（熔断期间同理）；
 *   ai.bridge.fallback.enabled=false → 异常经翻译器包装后抛出，不吞错。
 * ============================================================================
 */
public class SpringAiToLangChain4jChatModel implements ChatModel {

    private static final Logger log = LoggerFactory.getLogger(SpringAiToLangChain4jChatModel.class);

    private final org.springframework.ai.chat.model.ChatModel delegate;
    private final BridgeMessageMapper mapper;
    private final BridgeCircuitBreaker breaker;
    private final BridgeExceptionTranslator translator;
    private final BridgeProperties properties;

    public SpringAiToLangChain4jChatModel(org.springframework.ai.chat.model.ChatModel delegate,
                                          BridgeMessageMapper mapper,
                                          BridgeCircuitBreaker breaker,
                                          BridgeExceptionTranslator translator,
                                          BridgeProperties properties) {
        this.delegate = delegate;
        this.mapper = mapper;
        this.breaker = breaker;
        this.translator = translator;
        this.properties = properties;
    }

    @Override
    public ChatResponse doChat(ChatRequest chatRequest) {
        List<ChatMessage> trimmed = mapper.trimToContextWindow(
                chatRequest.messages(), properties.getModel().getContextWindow());
        Prompt prompt = mapper.toPrompt(chatRequest, trimmed, properties);

        if (breaker.isOpen()) {
            log.warn("[Bridge] 熔断打开（连续失败 {} 次），跳过桥接增强，直接走原生 Spring AI 生成",
                    breaker.consecutiveFailures());
            return invokeNative(prompt, "熔断降级");
        }
        try {
            org.springframework.ai.chat.model.ChatResponse raw = delegate.call(prompt);
            breaker.recordSuccess();
            ChatResponse response = mapper.toLangChain4j(raw, properties.getModel().getName());
            log.debug("[Bridge] 非流式透传成功 model={} answerChars={}",
                    properties.getModel().getName(), response.aiMessage().text().length());
            return response;
        } catch (RuntimeException error) {
            breaker.recordFailure(error);
            log.warn("[Bridge] 非流式桥接调用失败 fallback={} cause={}",
                    properties.getFallback().isEnabled(), error.toString());
            if (properties.getFallback().isEnabled()) {
                return invokeNative(prompt, "异常降级");
            }
            throw translator.translate(error);
        }
    }

    /** 原生 Spring AI 生成路径（熔断期间或桥接异常后降级）。 */
    private ChatResponse invokeNative(Prompt prompt, String reason) {
        try {
            org.springframework.ai.chat.model.ChatResponse raw = delegate.call(prompt);
            breaker.recordSuccess();
            ChatResponse response = mapper.toLangChain4j(raw, properties.getModel().getName());
            log.warn("[BridgeFallback] {}：已切回原生 Spring AI 生成 answerChars={}",
                    reason, response.aiMessage().text() == null ? 0 : response.aiMessage().text().length());
            return response;
        } catch (RuntimeException second) {
            breaker.recordFailure(second);
            throw translator.translate(second);
        }
    }

    /** LangChain4j 侧读取的默认参数：全部来自 BridgeProperties（Nacos 热刷新即生效）。 */
    @Override
    public ChatRequestParameters defaultRequestParameters() {
        BridgeProperties.Model model = properties.getModel();
        return ChatRequestParameters.builder()
                .modelName(model.getName())
                .temperature(model.getTemperature())
                .topP(model.getTopP())
                .maxOutputTokens(model.getMaxTokens())
                .build();
    }

    /** 运维/单测观测：当前底层模型名。 */
    public String delegateModelName() {
        return properties.getModel().getName();
    }
}
