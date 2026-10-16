package com.rag.common.config;

import io.netty.channel.ChannelOption;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/**
 * ============================================================================
 * WebClient 配置
 * ----------------------------------------------------------------------------
 * 职责：
 *   提供共享的 {@link WebClient.Builder}，供 EmbeddingClient / ModelGateway /
 *   HealthController 调用 Ollama（OpenAI 兼容 /v1）。
 *
 * 生产注意事项（Prod）：
 *   - 演示代码（Demo）：全局连接超时固定 10s，读取超时由各调用点 .block(timeout) 控制；
 *   - 生产推荐写法：连接池参数独立调优、引入重试/熔断（Resilience4j）、
 *     对 LLM 长输出改用流式 SSE 调用而非 block()。
 */
@Configuration
public class WebClientConfig {

    /**
     * 共享 WebClient.Builder Bean（Spring Boot 自动配置会对其做定制，此处仅加连接超时）。
     *
     * @return WebClient.Builder
     */
    @Bean
    public WebClient.Builder webClientBuilder() {
        // 框架语句：Reactor Netty HTTP 客户端，设置连接建连超时
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader("Content-Type", "application/json")
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)); // 16MB，大文档 embedding 批量请求缓冲
    }
}
