package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

/**
 * ============================================================================
 * P10 桥接适配器（流式）：Spring AI StreamingChatModel → LangChain4j StreamingChatModel
 * ----------------------------------------------------------------------------
 * 分片语义（门禁④）：
 *   - 每个 Spring AI 分片取 delta 文本，按到达顺序原样回调 onPartialResponse，不合并、不重排、不丢片；
 *   - 正常结束回调 onCompleteResponse（携带累计全文 + token 用量）；
 *   - 无独立线程池：直接订阅 Spring AI 的 Flux（Reactor 共享调度），不新建 Executor。
 *
 * 降级语义：
 *   - 尚未产生任何分片时异常 → 若 fallback.enabled=true，改用原生 Spring AI 非流式生成后一次性回吐；
 *   - 已产生分片后异常 → 不再重放（避免重复内容），直接 onError 抛出翻译后的异常。
 * ============================================================================
 */
public class SpringAiToLangChain4jStreamingChatModel implements StreamingChatModel {

    private static final Logger log = LoggerFactory.getLogger(SpringAiToLangChain4jStreamingChatModel.class);

    private final org.springframework.ai.chat.model.ChatModel delegate;
    private final BridgeMessageMapper mapper;
    private final BridgeCircuitBreaker breaker;
    private final BridgeExceptionTranslator translator;
    private final BridgeProperties properties;

    public SpringAiToLangChain4jStreamingChatModel(org.springframework.ai.chat.model.ChatModel delegate,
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
    public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
        List<ChatMessage> trimmed = mapper.trimToContextWindow(
                chatRequest.messages(), properties.getModel().getContextWindow());
        Prompt prompt = mapper.toPrompt(chatRequest, trimmed, properties);
        StringBuilder answer = new StringBuilder();

        if (breaker.isOpen()) {
            log.warn("[Bridge] 熔断打开（连续失败 {} 次），流式请求直接走原生 Spring AI 生成",
                    breaker.consecutiveFailures());
            streamNative(prompt, handler, answer, "熔断降级");
            return;
        }

        delegate.stream(prompt).subscribe(
                chunk -> {
                    String delta = mapper.text(chunk);
                    if (!delta.isEmpty()) {
                        answer.append(delta);
                        handler.onPartialResponse(delta);
                    }
                },
                error -> {
                    breaker.recordFailure(error);
                    log.warn("[Bridge] 流式桥接失败 fallback={} emitted={} cause={}",
                            properties.getFallback().isEnabled(), answer.length(), error.toString());
                    if (answer.length() == 0 && properties.getFallback().isEnabled()) {
                        streamNative(prompt, handler, answer, "异常降级");
                    } else {
                        handler.onError(translator.translate(error));
                    }
                },
                () -> {
                    breaker.recordSuccess();
                    handler.onCompleteResponse(complete(answer.toString()));
                    log.debug("[Bridge] 流式透传完成 answerChars={} model={}",
                            answer.length(), properties.getModel().getName());
                });
    }

    /** 降级路径：原生 Spring AI 同步生成，一次性回吐，保持 LangChain4j 回调契约。 */
    private void streamNative(Prompt prompt, StreamingChatResponseHandler handler, StringBuilder answer, String reason) {
        try {
            String text = mapper.text(delegate.call(prompt));
            breaker.recordSuccess();
            if (!text.isEmpty()) {
                answer.append(text);
                handler.onPartialResponse(text);
            }
            handler.onCompleteResponse(complete(answer.toString()));
            log.warn("[BridgeFallback] {}：已切回原生 Spring AI 生成 answerChars={}", reason, text.length());
        } catch (RuntimeException second) {
            breaker.recordFailure(second);
            handler.onError(translator.translate(second));
        }
    }

    private ChatResponse complete(String text) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(text))
                .modelName(properties.getModel().getName())
                .build();
    }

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
}
