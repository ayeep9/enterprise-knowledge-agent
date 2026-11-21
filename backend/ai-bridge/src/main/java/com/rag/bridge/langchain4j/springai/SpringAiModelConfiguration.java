package com.rag.bridge.langchain4j.springai;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * P10 底层：Spring AI 模型接入（模型 API 统一入口 / 参数托管 / 热刷新）
 * ----------------------------------------------------------------------------
 * 为什么自行装配而不是引 starter：本项目模型访问本就集中在网关层（P5 ModelGateway），
 * 由 OpenAiChatModel 统一承接 OpenAI 兼容协议（Ollama / 云端同协议），避免 starter 自动装配
 * 与既有 rag.llm.* 配置、Nacos 双模式互相打架；Bean 只在本模块显式声明，能力边界清晰。
 *
 * 热刷新：{@code @RefreshScope} + Nacos {@code spring.cloud.nacos.config.refresh-enabled=true}
 * → 远端改 ai.bridge.model.temperature / top-p / max-tokens 后，Bean 被销毁重建，
 *   桥接适配器（作用域代理注入）自动拿到新参数，进程无需重启。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(BridgeProperties.class)
public class SpringAiModelConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SpringAiModelConfiguration.class);

    /** P14：URL 归一组件（无状态，可复用）。 */
    private final OpenAiCompatibleUrlResolver urlResolver = new OpenAiCompatibleUrlResolver();

    /**
     * Spring AI 原生 ChatModel（同时实现 StreamingChatModel：call 同步 / stream 流式）。
     *
     * @param properties 桥接层配置（模型名、端点、温度、top_p、max_tokens）
     * @return OpenAiChatModel
     */
    @Bean
    @RefreshScope
    public org.springframework.ai.chat.model.ChatModel springAiChatModel(BridgeProperties properties) {
        BridgeProperties.Model model = properties.getModel();
        String apiKey = model.getApiKey() == null || model.getApiKey().isBlank() ? "ollama" : model.getApiKey();
        // P14：先归一 baseUrl（识别是否已带 /v1），再用显式 completionsPath 拼接，避免 /v1/v1 双段
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved = urlResolver.resolve(
                model.getBaseUrl(), properties.getUrlCompat().isEnabled());
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(resolved.baseUrl())
                .apiKey(apiKey)
                .completionsPath(resolved.completionsPath())
                .embeddingsPath(resolved.embeddingsPath())
                .build();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model.getName())
                .temperature(model.getTemperature())
                .topP(model.getTopP())
                .maxTokens(model.getMaxTokens())
                .build();
        log.info("[SpringAiModel] (re)build OpenAiChatModel baseUrl={} -> {} completionsPath={} finalUrl={} model={} temperature={} topP={} maxTokens={} contextWindow={} (Nacos 变更即触发重建)",
                resolved.originalBaseUrl(), resolved.baseUrl(), resolved.completionsPath(), resolved.completionsUrl(),
                model.getName(), model.getTemperature(), model.getTopP(), model.getMaxTokens(), model.getContextWindow());
        log.info("[SpringAiModel] URL 归一说明={} urlCompat={} v1Stripped={}",
                resolved.note(), properties.getUrlCompat().isEnabled(), resolved.v1Stripped());
        return OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(options)
                .build();
    }
}
