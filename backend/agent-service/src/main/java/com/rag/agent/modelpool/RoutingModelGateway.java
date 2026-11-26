package com.rag.agent.modelpool;

import com.rag.agent.engine.AgentEngineSettings;
import com.rag.common.config.LlmProperties;
import com.rag.common.llm.ModelGateway;
import com.rag.common.llm.OpenAiCompatModelGateway;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * ============================================================================
 * 路由 ModelGateway RoutingModelGateway（P28：自研状态机侧模型路由）
 * ----------------------------------------------------------------------------
 * 自研引擎（MainAgent/RagSubAgent/QueryAnalyzer/ToolRouter）统一注入 ModelGateway，
 * 本类作为 @Primary 装饰器：每次调用先路由（引擎=self-built），再委托按端点构建的
 * OpenAiCompatModelGateway 实例，失败计入熔断并自动切备用（门禁④）。
 * 路由关闭 / 未配置模型池 → 直接委托原有默认网关（软回滚，行为零变化）。
 * ============================================================================
 */
@Slf4j
@Component
@Primary
public class RoutingModelGateway implements ModelGateway {

    /** 本类服务的引擎。 */
    private static final String ENGINE = AgentEngineSettings.MODE_SELF_BUILT;

    private final OpenAiCompatModelGateway defaultGateway;

    private final ModelRouteInterceptor interceptor;

    private final ModelCircuitBreaker breaker;

    private final ModelRouteMetrics metrics;

    private final LlmProperties llmProperties;

    private final ObjectProvider<WebClient.Builder> webClientBuilderProvider;

    private final ModelRouteSettings settings;

    /** 端点签名 → 网关实例。 */
    private final Map<String, OpenAiCompatModelGateway> gateways = new ConcurrentHashMap<>();

    public RoutingModelGateway(OpenAiCompatModelGateway defaultGateway,
                               ModelRouteInterceptor interceptor,
                               ModelCircuitBreaker breaker,
                               ModelRouteMetrics metrics,
                               LlmProperties llmProperties,
                               ObjectProvider<WebClient.Builder> webClientBuilderProvider,
                               ModelRouteSettings settings) {
        this.defaultGateway = defaultGateway;
        this.interceptor = interceptor;
        this.breaker = breaker;
        this.metrics = metrics;
        this.llmProperties = llmProperties;
        this.webClientBuilderProvider = webClientBuilderProvider;
        this.settings = settings;
    }

    @Override
    public ChatResult chat(List<ChatMessage> messages) {
        RouteDecision decision = interceptor.begin(ENGINE);
        if (!decision.usable()) {
            return defaultGateway.chat(messages);
        }
        try {
            return invokeChat(messages, decision);
        } catch (RuntimeException first) {
            RouteDecision fallback = interceptor.fallback(ENGINE, decision.modelId());
            if (fallback == null) {
                throw first;
            }
            log.warn("[ModelRoute] 自研引擎主模型失败，切备用 from={} to={}", decision.modelId(), fallback.modelId());
            return invokeChat(messages, fallback);
        }
    }

    @Override
    public ToolChatResult chatWithTools(List<RichMessage> messages, List<Map<String, Object>> tools) {
        RouteDecision decision = interceptor.begin(ENGINE);
        if (!decision.usable()) {
            return defaultGateway.chatWithTools(messages, tools);
        }
        try {
            return invokeTools(messages, tools, decision);
        } catch (RuntimeException first) {
            RouteDecision fallback = interceptor.fallback(ENGINE, decision.modelId());
            if (fallback == null) {
                throw first;
            }
            log.warn("[ModelRoute] 自研引擎主模型失败(tools)，切备用 from={} to={}",
                    decision.modelId(), fallback.modelId());
            return invokeTools(messages, tools, fallback);
        }
    }

    @Override
    public ChatResult streamChat(List<ChatMessage> messages, Consumer<String> onToken) {
        RouteDecision decision = interceptor.begin(ENGINE);
        if (!decision.usable()) {
            return defaultGateway.streamChat(messages, onToken);
        }
        try {
            return invokeStream(messages, onToken, decision);
        } catch (RuntimeException first) {
            RouteDecision fallback = interceptor.fallback(ENGINE, decision.modelId());
            if (fallback == null) {
                throw first;
            }
            log.warn("[ModelRoute] 自研引擎流式主模型失败，切备用 from={} to={}", decision.modelId(), fallback.modelId());
            return invokeStream(messages, onToken, fallback);
        }
    }

    @Override
    public String modelName() {
        String routed = MDC.get(ModelRouteInterceptor.MDC_MODEL_ID);
        return routed == null || routed.isBlank() ? defaultGateway.modelName() : routed;
    }

    private ChatResult invokeChat(List<ChatMessage> messages, RouteDecision decision) {
        long start = System.currentTimeMillis();
        try {
            ChatResult r = gatewayFor(decision).chat(messages);
            record(decision, true, System.currentTimeMillis() - start);
            return r;
        } catch (RuntimeException e) {
            record(decision, false, System.currentTimeMillis() - start);
            throw e;
        }
    }

    private ToolChatResult invokeTools(List<RichMessage> messages, List<Map<String, Object>> tools,
                                       RouteDecision decision) {
        long start = System.currentTimeMillis();
        try {
            ToolChatResult r = gatewayFor(decision).chatWithTools(messages, tools);
            record(decision, true, System.currentTimeMillis() - start);
            return r;
        } catch (RuntimeException e) {
            record(decision, false, System.currentTimeMillis() - start);
            throw e;
        }
    }

    private ChatResult invokeStream(List<ChatMessage> messages, Consumer<String> onToken, RouteDecision decision) {
        long start = System.currentTimeMillis();
        try {
            ChatResult r = gatewayFor(decision).streamChat(messages, onToken);
            record(decision, true, System.currentTimeMillis() - start);
            return r;
        } catch (RuntimeException e) {
            record(decision, false, System.currentTimeMillis() - start);
            throw e;
        }
    }

    private void record(RouteDecision decision, boolean success, long costMs) {
        if (success) {
            breaker.onSuccess(ENGINE, decision.modelId());
            long timeout = settings.breaker().getTimeoutMs();
            if (timeout > 0 && costMs > timeout) {
                breaker.onFailure(ENGINE, decision.modelId(), "超时 " + costMs + "ms > " + timeout + "ms");
            }
        } else {
            breaker.onFailure(ENGINE, decision.modelId(), "调用异常");
        }
        metrics.recordCall(ENGINE, decision.modelId(), success, costMs);
    }

    /** 端点 → 网关（懒构建 + 缓存；每个端点独立 base-url/api-key/model/超时）。 */
    private OpenAiCompatModelGateway gatewayFor(RouteDecision decision) {
        ModelPoolProperties.ModelEndpoint ep = decision.endpoint();
        String key = (ep.getBaseUrl() == null ? "" : ep.getBaseUrl()) + "|"
                + ep.getModel() + "|" + ep.getApiKey() + "|" + ep.getTimeoutSeconds() + "|" + ep.getTemperature();
        return gateways.computeIfAbsent(key, k -> buildGateway(ep));
    }

    private OpenAiCompatModelGateway buildGateway(ModelPoolProperties.ModelEndpoint ep) {
        LlmProperties copy = new LlmProperties();
        copy.setBaseUrl(ep.getBaseUrl() == null || ep.getBaseUrl().isBlank()
                ? llmProperties.getBaseUrl() : ep.getBaseUrl());
        copy.setApiKey(ep.getApiKey() == null || ep.getApiKey().isBlank()
                ? llmProperties.getApiKey() : ep.getApiKey());
        copy.setModel(ep.getModel() == null || ep.getModel().isBlank()
                ? llmProperties.getModel() : ep.getModel());
        copy.setTemperature(ep.getTemperature());
        copy.setTimeoutSeconds(ep.getTimeoutSeconds() > 0
                ? ep.getTimeoutSeconds() : llmProperties.getTimeoutSeconds());
        copy.setConnectTimeoutSeconds(llmProperties.getConnectTimeoutSeconds());
        copy.setGatewayType(llmProperties.getGatewayType());
        copy.setStreamEnabled(llmProperties.isStreamEnabled());
        WebClient.Builder builder = webClientBuilderProvider.getIfAvailable(WebClient::builder);
        OpenAiCompatModelGateway gateway = new OpenAiCompatModelGateway(copy, builder);
        gateway.init();
        log.info("[ModelRoute] 构建自研模型网关 modelId={} base={} model={}",
                ep.getId(), copy.getBaseUrl(), copy.getModel());
        return gateway;
    }
}
