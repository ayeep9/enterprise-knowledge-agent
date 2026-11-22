package com.rag.bridge.langchain4j.stream;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * P15 流式输出装配（总开关 ai.agent.stream.enabled）
 * ----------------------------------------------------------------------------
 * - enabled=true（默认）：装配 SseAgentStreamAdapter，由 gateway 的标准 SSE 接口使用；
 * - enabled=false：Bean 不加载，gateway 的 /internal/agent/stream/chat 返回 503，
 *   存量 /api/chat/stream（P5-C 旧流式）完全不受影响（门禁⑦软回滚）。
 *
 * StreamProperties 由 @EnableConfigurationProperties 注册为配置 Bean，Nacos 刷新时由
 * ConfigurationPropertiesRebinder 就地重新绑定，适配器每次 start() 读取最新值（免重启）。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = StreamEnvironmentPostProcessor.ENABLED_PROPERTY, havingValue = "true",
        matchIfMissing = true)
@EnableConfigurationProperties({StreamProperties.class, StreamRouteProperties.class})
public class StreamConfiguration {

    /**
     * 注册流式适配器。
     *
     * @param properties 流式配置
     * @return 适配器
     */
    @Bean
    public SseAgentStreamAdapter sseAgentStreamAdapter(StreamProperties properties) {
        return new SseAgentStreamAdapter(properties);
    }
}