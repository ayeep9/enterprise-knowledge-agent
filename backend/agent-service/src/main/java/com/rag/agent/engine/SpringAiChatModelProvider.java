package com.rag.agent.engine;

import com.rag.agent.modelpool.ModelCircuitBreaker;
import com.rag.agent.modelpool.ModelRouteInterceptor;
import com.rag.agent.modelpool.ModelRouteMetrics;
import com.rag.agent.modelpool.ModelRouteSettings;
import com.rag.agent.modelpool.RoutingChatModel;
import com.rag.common.config.LlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * ChatModel 供给 SpringAiChatModelProvider（P26：复用 rag.llm.* 模型配置）
 * ----------------------------------------------------------------------------
 * 优先使用容器内已有的 Spring AI ChatModel（如 ai-bridge 的 @RefreshScope Bean）；
 * 若不存在（agent-service 独立启动、未装配 ai-bridge），则按 rag.llm.* 现场构建
 * OpenAiChatModel（Ollama / 任意 OpenAI 兼容云端端点均可）。
 *
 * 说明：此处只服务 SpringAI Alibaba 主线；自研引擎仍走 ModelGateway，互不干扰。
 */
@Slf4j
@Component
public class SpringAiChatModelProvider {

    private final ObjectProvider<ChatModel> providedChatModel;
    private final LlmProperties llmProperties;
    private final SpringAiAgentProperties springAiProperties;

    /** P28：模型路由配置（关闭时直接返回原有单模型）。 */
    private final ModelRouteSettings routeSettings;
    private final ModelRouteInterceptor routeInterceptor;
    private final ModelCircuitBreaker circuitBreaker;
    private final ModelRouteMetrics routeMetrics;

    /** P28：路由 ChatModel（懒构建，内部按端点缓存真实模型）。 */
    private volatile RoutingChatModel routingModel;

    /** 懒构建的兜底模型（volatile 双检，避免并发重复构建） */
    private volatile ChatModel fallbackModel;

    public SpringAiChatModelProvider(ObjectProvider<ChatModel> providedChatModel,
                                     LlmProperties llmProperties,
                                     SpringAiAgentProperties springAiProperties,
                                     ModelRouteSettings routeSettings,
                                     ModelRouteInterceptor routeInterceptor,
                                     ModelCircuitBreaker circuitBreaker,
                                     ModelRouteMetrics routeMetrics) {
        this.providedChatModel = providedChatModel;
        this.llmProperties = llmProperties;
        this.springAiProperties = springAiProperties;
        this.routeSettings = routeSettings;
        this.routeInterceptor = routeInterceptor;
        this.circuitBreaker = circuitBreaker;
        this.routeMetrics = routeMetrics;
    }

    /**
     * 取可用 ChatModel。
     *
     * @return ChatModel；配置不可用时返回 null（调用方降级自研引擎）
     */
    public ChatModel get() {
        // P28：模型路由开启 → 返回路由 ChatModel（未配置模型池时内部等价直连）
        if (routeSettings.enabled()) {
            RoutingChatModel routed = routingModel;
            if (routed == null) {
                synchronized (this) {
                    routed = routingModel;
                    if (routed == null) {
                        routed = new RoutingChatModel(this::defaultModel, routeInterceptor,
                                circuitBreaker, routeMetrics, llmProperties, routeSettings);
                        routingModel = routed;
                    }
                }
            }
            return routed;
        }
        return defaultModel();
    }

    /**
     * 原有单模型直连（路由关闭/未配置模型池时的默认模型）。
     *
     * @return ChatModel；不可用返回 null
     */
    public ChatModel defaultModel() {
        ChatModel provided = providedChatModel.getIfAvailable();
        if (provided != null) {
            return provided;
        }
        if (!springAiProperties.isEnabled()) {
            return null;
        }
        ChatModel local = fallbackModel;
        if (local == null) {
            synchronized (this) {
                local = fallbackModel;
                if (local == null) {
                    try {
                        local = buildFromLlmProperties();
                        fallbackModel = local;
                    } catch (Exception e) {
                        log.warn("[SpringAI] 构建 OpenAiChatModel 失败，SpringAI 引擎不可用: {}", e.getMessage());
                        return null;
                    }
                }
            }
        }
        return local;
    }

    /**
     * 模型信息（健康检查/门禁脚本展示用）。
     *
     * @return baseUrl/model/source
     */
    public Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source", providedChatModel.getIfAvailable() != null ? "container" : "rag.llm");
        m.put("baseUrl", llmProperties.getBaseUrl());
        m.put("model", llmProperties.getModel());
        m.put("available", get() != null);
        return m;
    }

    /**
     * 按 rag.llm.* 构建 OpenAI 兼容 ChatModel（与 ai-bridge 的 URL 归一规则一致：
     * baseUrl 去掉尾部 /v1，completionsPath 固定 /v1/chat/completions）。
     */
    private ChatModel buildFromLlmProperties() {
        String base = llmProperties.getBaseUrl() == null ? "" : llmProperties.getBaseUrl().trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/v1")) {
            base = base.substring(0, base.length() - 3);
        }
        if (base.isBlank()) {
            base = "http://localhost:11434";
        }
        String apiKey = llmProperties.getApiKey() == null || llmProperties.getApiKey().isBlank()
                ? "ollama" : llmProperties.getApiKey();
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(base)
                .apiKey(apiKey)
                .completionsPath("/v1/chat/completions")
                .build();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(llmProperties.getModel())
                .temperature(llmProperties.getTemperature())
                .build();
        log.info("[SpringAI] 使用 rag.llm 构建 ChatModel baseUrl={}, model={}", base, llmProperties.getModel());
        return OpenAiChatModel.builder().openAiApi(api).defaultOptions(options).build();
    }
}