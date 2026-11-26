package com.rag.agent.modelpool;

import com.rag.agent.engine.AgentEngineSettings;
import com.rag.common.config.LlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * ============================================================================
 * 路由 ChatModel RoutingChatModel（P28：SpringAI 桥接层模型替换入口）
 * ----------------------------------------------------------------------------
 * SpringAI Alibaba ReactAgent 只依赖 ChatModel 接口，因此在 ChatModel 层做路由
 * 即可实现"换模型不改编排代码"（硬约束 1）。每次 call/stream：
 *   1. {@link ModelRouteInterceptor} 解析路由（引擎=spring-ai-alibaba）；
 *   2. 按端点懒构建 OpenAiChatModel（base-url/model/temperature 独立）；
 *   3. 失败计入 {@link ModelCircuitBreaker}，并按备用模型自动重试一次（门禁④）；
 *   4. 记录 rag_model_route_total / rag_model_call_duration_seconds（门禁⑤）。
 * 路由关闭或该引擎未配置模型池时，直接委托 defaultSupplier（原有单模型）。
 * ============================================================================
 */
@Slf4j
public class RoutingChatModel implements ChatModel {

    /** 本类服务的引擎。 */
    private static final String ENGINE = AgentEngineSettings.MODE_SPRING_AI;

    private final Supplier<ChatModel> defaultSupplier;

    private final ModelRouteInterceptor interceptor;

    private final ModelCircuitBreaker breaker;

    private final ModelRouteMetrics metrics;

    private final LlmProperties llmProperties;

    private final ModelRouteSettings settings;

    /** 端点签名 → ChatModel。 */
    private final Map<String, ChatModel> models = new ConcurrentHashMap<>();

    public RoutingChatModel(Supplier<ChatModel> defaultSupplier, ModelRouteInterceptor interceptor,
                            ModelCircuitBreaker breaker, ModelRouteMetrics metrics,
                            LlmProperties llmProperties, ModelRouteSettings settings) {
        this.defaultSupplier = defaultSupplier;
        this.interceptor = interceptor;
        this.breaker = breaker;
        this.metrics = metrics;
        this.llmProperties = llmProperties;
        this.settings = settings;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        RouteDecision decision = interceptor.begin(ENGINE);
        if (!decision.usable()) {
            return defaultSupplier.get().call(prompt);
        }
        try {
            return invoke(prompt, decision);
        } catch (RuntimeException first) {
            RouteDecision fallback = interceptor.fallback(ENGINE, decision.modelId());
            if (fallback == null) {
                throw first;
            }
            log.warn("[ModelRoute] 主模型失败，自动切备用 engine={} from={} to={} cause={}",
                    ENGINE, decision.modelId(), fallback.modelId(), first.getMessage());
            return invoke(prompt, fallback);
        }
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        RouteDecision decision = interceptor.begin(ENGINE);
        if (!decision.usable()) {
            return defaultSupplier.get().stream(prompt);
        }
        return streamWith(prompt, decision, true);
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return defaultSupplier.get().getDefaultOptions();
    }

    /** 单次调用（含熔断/指标/超时阈值判定）。 */
    private ChatResponse invoke(Prompt prompt, RouteDecision decision) {
        long start = System.currentTimeMillis();
        try {
            ChatResponse response = modelFor(decision).call(prompt);
            long cost = System.currentTimeMillis() - start;
            breaker.onSuccess(ENGINE, decision.modelId());
            metrics.recordCall(ENGINE, decision.modelId(), true, cost);
            checkTimeout(decision, cost);
            return response;
        } catch (RuntimeException e) {
            long cost = System.currentTimeMillis() - start;
            breaker.onFailure(ENGINE, decision.modelId(), e.getClass().getSimpleName() + ": " + e.getMessage());
            metrics.recordCall(ENGINE, decision.modelId(), false, cost);
            throw e;
        }
    }

    /** 流式调用：完成/失败时记熔断与指标；失败按备用模型重订阅一次。 */
    private Flux<ChatResponse> streamWith(Prompt prompt, RouteDecision decision, boolean allowFallback) {
        long start = System.currentTimeMillis();
        return modelFor(decision).stream(prompt)
                .doOnComplete(() -> {
                    long cost = System.currentTimeMillis() - start;
                    breaker.onSuccess(ENGINE, decision.modelId());
                    metrics.recordCall(ENGINE, decision.modelId(), true, cost);
                    checkTimeout(decision, cost);
                })
                .onErrorResume(error -> {
                    long cost = System.currentTimeMillis() - start;
                    breaker.onFailure(ENGINE, decision.modelId(), error.getClass().getSimpleName() + ": " + error.getMessage());
                    metrics.recordCall(ENGINE, decision.modelId(), false, cost);
                    if (!allowFallback) {
                        return Flux.error(error);
                    }
                    RouteDecision fallback = interceptor.fallback(ENGINE, decision.modelId());
                    if (fallback == null) {
                        return Flux.error(error);
                    }
                    log.warn("[ModelRoute] 流式主模型失败，切备用 engine={} from={} to={}",
                            ENGINE, decision.modelId(), fallback.modelId());
                    return streamWith(prompt, fallback, false);
                });
    }

    /** 耗时超过阈值按失败计（熔断"超时阈值"规则）。 */
    private void checkTimeout(RouteDecision decision, long costMs) {
        long timeout = breakerTimeoutMs();
        if (timeout > 0 && costMs > timeout) {
            breaker.onFailure(ENGINE, decision.modelId(), "超时 " + costMs + "ms > " + timeout + "ms");
        }
    }

    private long breakerTimeoutMs() {
        return settings.breaker().getTimeoutMs();
    }

    /** 端点 → ChatModel（懒构建 + 缓存）。 */
    private ChatModel modelFor(RouteDecision decision) {
        ModelPoolProperties.ModelEndpoint ep = decision.endpoint();
        String key = signature(ep);
        return models.computeIfAbsent(key, k -> build(ep));
    }

    private String signature(ModelPoolProperties.ModelEndpoint ep) {
        return (ep.getBaseUrl() == null ? "" : ep.getBaseUrl()) + "|"
                + (ep.getModel() == null ? "" : ep.getModel()) + "|"
                + ep.getTemperature() + "|" + (ep.getApiKey() == null ? "" : ep.getApiKey());
    }

    private ChatModel build(ModelPoolProperties.ModelEndpoint ep) {
        String base = ep.getBaseUrl() == null || ep.getBaseUrl().isBlank()
                ? llmProperties.getBaseUrl() : ep.getBaseUrl();
        base = normalize(base);
        String apiKey = ep.getApiKey() == null || ep.getApiKey().isBlank()
                ? (llmProperties.getApiKey() == null || llmProperties.getApiKey().isBlank()
                    ? "ollama" : llmProperties.getApiKey())
                : ep.getApiKey();
        String model = ep.getModel() == null || ep.getModel().isBlank()
                ? llmProperties.getModel() : ep.getModel();
        // 硬性约束4：单次调用必须有超时上界；同时关闭 Spring AI 默认 10 次重试，
        // 否则死端点会把"自动切备用"拖成分钟级（P28 门禁④ 实测踩坑）。
        long timeoutMs = Math.max(1000L, settings.breaker().getTimeoutMs());
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        requestFactory.setReadTimeout(Duration.ofMillis(timeoutMs));
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(base)
                .apiKey(apiKey)
                .completionsPath("/v1/chat/completions")
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                .build();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(ep.getTemperature())
                .build();
        log.info("[ModelRoute] 构建 SpringAI 模型 modelId={} base={} model={}", ep.getId(), base, model);
        return OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(options)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
                .build();
    }

    private String normalize(String baseUrl) {
        String v = baseUrl == null ? "" : baseUrl.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        if (v.endsWith("/v1")) {
            v = v.substring(0, v.length() - 3);
        }
        return v.isBlank() ? "http://localhost:11434" : v;
    }
}