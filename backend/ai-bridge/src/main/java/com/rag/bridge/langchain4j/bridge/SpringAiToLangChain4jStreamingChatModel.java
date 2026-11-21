package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import com.rag.bridge.langchain4j.stream.CancelableStreamingChatModel;
import com.rag.bridge.langchain4j.stream.StreamCancellation;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.Disposable;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ============================================================================
 * P10/P15 桥接适配器（流式）：Spring AI StreamingChatModel → LangChain4j StreamingChatModel
 * ----------------------------------------------------------------------------
 * 分片语义（P15 门禁④）：
 *   - 每个 Spring AI 分片取 delta 文本，按到达顺序原样回调 onPartialResponse，不合并、不重排、不丢片；
 *   - 正常结束回调 onCompleteResponse（携带累计全文）；
 *   - 无独立线程池：直接订阅 Spring AI 的 Flux（Reactor 共享调度），不新建 Executor。
 *
 * P15 断连取消（门禁③）：
 *   - 实现 CancelableStreamingChatModel，每次调用返回独立的 StreamCancellation；
 *   - 取消状态与 Disposable 均为「每次调用」隔离（StreamContext），单例 Bean 可并发服务多条流，
 *     任一流取消/结束后不会影响后续请求（P15 实测发现的致命缺陷修复）；
 *   - cancel() 先置本次调用的 cancelled 闸门，再 Disposable.dispose() 取消上游订阅，
 *     之后到达的分片/完成/错误一律丢弃。
 *
 * 降级语义：
 *   - 尚未产生任何分片时异常 → 若 fallback.enabled=true，改用原生 Spring AI 非流式生成后一次性回吐；
 *   - 已产生分片后异常 → 不再重放（避免重复内容），直接 onError 抛出翻译后的异常。
 * ============================================================================
 */
public class SpringAiToLangChain4jStreamingChatModel implements CancelableStreamingChatModel {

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
        doChatCancelable(chatRequest, handler);
    }

    @Override
    public StreamCancellation doChatCancelable(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
        StreamContext context = new StreamContext();
        List<ChatMessage> trimmed = mapper.trimToContextWindow(
                chatRequest.messages(), properties.getModel().getContextWindow());
        Prompt prompt = mapper.toPrompt(chatRequest, trimmed, properties);
        StringBuilder answer = new StringBuilder();

        if (breaker.isOpen()) {
            log.warn("[Bridge] 熔断打开（连续失败 {} 次），流式请求直接走原生 Spring AI 生成",
                    breaker.consecutiveFailures());
            streamNative(prompt, handler, answer, context, "熔断降级");
            return context.cancellation;
        }

        Disposable disposable = delegate.stream(prompt).subscribe(
                chunk -> {
                    if (context.cancelled.get()) {
                        return;
                    }
                    String delta = mapper.text(chunk);
                    if (!delta.isEmpty()) {
                        answer.append(delta);
                        handler.onPartialResponse(delta);
                    }
                },
                error -> {
                    if (context.cancelled.get()) {
                        log.debug("[Bridge] 已取消，忽略上游错误 {}", error.toString());
                        return;
                    }
                    breaker.recordFailure(error);
                    log.warn("[Bridge] 流式桥接失败 fallback={} emitted={} cause={}",
                            properties.getFallback().isEnabled(), answer.length(), error.toString());
                    if (answer.length() == 0 && properties.getFallback().isEnabled()) {
                        streamNative(prompt, handler, answer, context, "异常降级");
                    } else {
                        handler.onError(translator.translate(error));
                    }
                },
                () -> {
                    if (context.cancelled.get()) {
                        log.debug("[Bridge] 已取消，忽略上游完成回调");
                        return;
                    }
                    breaker.recordSuccess();
                    handler.onCompleteResponse(complete(answer.toString()));
                    log.debug("[Bridge] 流式透传完成 answerChars={} model={}",
                            answer.length(), properties.getModel().getName());
                });
        context.subscription.set(disposable);
        if (context.cancelled.get()) {
            // 竞态：订阅创建期间已被取消 → 立刻释放
            disposeQuietly(disposable);
        }
        return context.cancellation;
    }

    /**
     * 单次流调用的取消上下文：隔离 cancelled 闸门与 Disposable，支持单例 Bean 并发多流。
     */
    private final class StreamContext {

        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        private final AtomicReference<Disposable> subscription = new AtomicReference<>();

        private final StreamCancellation cancellation = new StreamCancellation() {
            @Override
            public void cancel() {
                boolean first = cancelled.compareAndSet(false, true);
                Disposable current = subscription.get();
                if (current != null) {
                    disposeQuietly(current);
                }
                if (first) {
                    log.info("[Bridge] 流式订阅已取消 model={} disposed={}", properties.getModel().getName(),
                            current != null && current.isDisposed());
                }
            }

            @Override
            public boolean cancelled() {
                return cancelled.get();
            }
        };
    }

    private void disposeQuietly(Disposable disposable) {
        try {
            if (!disposable.isDisposed()) {
                disposable.dispose();
            }
        } catch (RuntimeException ex) {
            log.warn("[Bridge] 取消订阅异常 {}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 降级路径：原生 Spring AI 同步生成，一次性回吐，保持 LangChain4j 回调契约。 */
    private void streamNative(Prompt prompt, StreamingChatResponseHandler handler, StringBuilder answer,
                              StreamContext context, String reason) {
        if (context.cancelled.get()) {
            return;
        }
        try {
            String text = mapper.text(delegate.call(prompt));
            if (context.cancelled.get()) {
                return;
            }
            breaker.recordSuccess();
            if (!text.isEmpty()) {
                answer.append(text);
                handler.onPartialResponse(text);
            }
            handler.onCompleteResponse(complete(answer.toString()));
            log.warn("[BridgeFallback] {}：已切回原生 Spring AI 生成 answerChars={}", reason, text.length());
        } catch (RuntimeException second) {
            if (context.cancelled.get()) {
                return;
            }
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
