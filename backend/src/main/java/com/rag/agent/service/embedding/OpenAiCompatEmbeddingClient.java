package com.rag.agent.service.embedding;

import com.rag.agent.common.BizException;
import com.rag.agent.common.ErrorCode;
import com.rag.agent.config.EmbeddingProperties;
import com.rag.agent.service.tool.ResilientExecutor;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * OpenAI 兼容 Embedding 客户端（P5：通用化，原 OllamaEmbeddingClient 重命名）
 * ----------------------------------------------------------------------------
 * 协议本就是 OpenAI 兼容 POST {base-url}/embeddings，与具体厂商无关：
 *   默认连本地 Ollama（bge-m3），改 base-url/api-key 即可切任意 OpenAI 兼容 Embedding API。
 * 条件装配：rag.embedding.gateway-type=openai-compat（缺省即此实现）。
 *
 * P5 完善点（与 LLM 网关同构）：
 *   - api-key 非空自动加 Authorization: Bearer；空则不发鉴权头；
 *   - 连接超时（netty connector）与读取超时（block）分离；
 *   - 统一异常：HTTP 4xx/连接失败/读取超时/响应缺 data → EMBEDDING_UNAVAILABLE，
 *     日志记录原始状态码；embedding 为幂等纯计算，仍包 ResilientExecutor 做瞬态重试。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rag.embedding.gateway-type", havingValue = "openai-compat", matchIfMissing = true)
public class OpenAiCompatEmbeddingClient implements EmbeddingClient {

    /** Embedding 配置属性 */
    private final EmbeddingProperties props;

    /** Spring 注入的 WebClient.Builder */
    private final WebClient.Builder webClientBuilder;

    /** P2 项6：只读重试防护（embedding 是纯计算，幂等可安全重试） */
    private final ResilientExecutor resilient;

    /** 实际发起调用的 WebClient（@PostConstruct 中按 base-url 构建） */
    private WebClient webClient;

    /**
     * Spring 构造注入。
     *
     * @param props           Embedding 配置
     * @param webClientBuilder 共享 Builder
     * @param resilient       P2 项6 重试防护
     */
    @Autowired
    public OpenAiCompatEmbeddingClient(EmbeddingProperties props, WebClient.Builder webClientBuilder,
                                       ResilientExecutor resilient) {
        this.props = props;
        this.webClientBuilder = webClientBuilder;
        this.resilient = resilient;
    }

    /**
     * 测试包可见注入点：单测可直接替换为指向 MockWebServer 的 WebClient。
     *
     * @param webClient 测试用 WebClient
     */
    void setWebClient(WebClient webClient) {
        this.webClient = webClient;
    }

    /** 按配置 base-url + 连接超时 + 可选鉴权构建 WebClient。 */
    @PostConstruct
    public void init() {
        HttpClient httpClient = HttpClient.create()
                .responseTimeout(Duration.ofSeconds(props.getTimeoutSeconds()));
        WebClient.Builder b = webClientBuilder.baseUrl(props.getBaseUrl())
                .clientConnector(new ReactorClientHttpConnector(httpClient));
        if (props.getApiKey() != null && !props.getApiKey().isBlank()) {
            b.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + props.getApiKey());
        }
        this.webClient = b.build();
        log.info("[OpenAiCompatEmbeddingClient] 初始化 base-url={}, model={}, dim={}, gateway={}",
                props.getBaseUrl(), props.getModel(), props.getDimension(), props.getGatewayType());
    }

    /**
     * 批量向量化。
     *
     * @param texts 文本列表
     * @return 向量列表（与入参等长同序）
     */
    @Override
    public List<List<Float>> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return new ArrayList<>();
        }
        try {
            Map<String, Object> body = Map.of("model", props.getModel(), "input", texts);
            // P2 项6：embedding 为纯计算/幂等，包进 ResilientExecutor 做瞬态重试
            @SuppressWarnings("unchecked")
            Map<String, Object> resp = resilient.execute("embedding", true, () -> doEmbed(body));
            if (resp == null || !resp.containsKey("data")) {
                throw new BizException(ErrorCode.EMBEDDING_UNAVAILABLE, "响应缺少 data 字段");
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> data = (List<Map<String, Object>>) resp.get("data");
            List<List<Float>> vectors = new ArrayList<>(data.size());
            for (Map<String, Object> item : data) {
                @SuppressWarnings("unchecked")
                List<Double> raw = (List<Double>) item.get("embedding");
                List<Float> vec = new ArrayList<>(raw.size());
                for (Double d : raw) {
                    vec.add(d.floatValue());
                }
                vectors.add(vec);
            }
            return vectors;
        } catch (BizException e) {
            throw e;
        }
    }

    /**
     * 单次 HTTP 调用 + 统一异常映射（连接失败/HTTP 4xx/超时 → EMBEDDING_UNAVAILABLE）。
     *
     * @param body 请求体
     * @return 响应 Map
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> doEmbed(Map<String, Object> body) {
        try {
            return (Map<String, Object>) webClient.post()
                    .uri("/embeddings")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(Duration.ofSeconds(props.getTimeoutSeconds()));
        } catch (WebClientResponseException e) {
            log.error("[OpenAiCompatEmbeddingClient] HTTP {}: {}",
                    e.getStatusCode().value(), e.getResponseBodyAsString());
            throw new BizException(ErrorCode.EMBEDDING_UNAVAILABLE,
                    "Embedding HTTP " + e.getStatusCode().value());
        } catch (Exception e) {
            // reactive block 把连接失败/超时包成 RuntimeException；按因果链归类
            Throwable c = rootCause(e);
            if (c instanceof java.net.ConnectException || c instanceof java.net.SocketException) {
                log.error("[OpenAiCompatEmbeddingClient] 连接失败 base-url={}", props.getBaseUrl());
                throw new BizException(ErrorCode.EMBEDDING_UNAVAILABLE, "Embedding 连接失败");
            }
            if (c instanceof java.util.concurrent.TimeoutException
                    || c instanceof reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException) {
                throw new BizException(ErrorCode.EMBEDDING_UNAVAILABLE, "Embedding 读取超时");
            }
            log.error("[OpenAiCompatEmbeddingClient] 调用 embedding 失败", e);
            throw new BizException(ErrorCode.EMBEDDING_UNAVAILABLE, e.getMessage());
        }
    }

    /** 取异常链根因。 */
    private Throwable rootCause(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c;
    }

    /**
     * 返回配置维度。
     *
     * @return 维度
     */
    @Override
    public int dimension() {
        return props.getDimension();
    }
}
