package com.rag.agent.controller;

import com.rag.agent.common.ApiResponse;
import com.rag.agent.config.LlmProperties;
import com.rag.agent.config.MinioProperties;
import com.rag.agent.config.MilvusProperties;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.minio.MinioClient;
import io.minio.BucketExistsArgs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 健康检查控制器（契约 §6：GET /api/health）
 * ----------------------------------------------------------------------------
 * 探测 mysql/redis/milvus/minio/ollama 五项依赖 UP/DOWN，
 * 每项独立 try-catch，单项失败不影响其他项探测。
 *
 * 演示代码（Demo）：每次请求实时探测，未做缓存；
 * 生产推荐写法（Prod）：探测结果缓存 5-10s，配合 k8s liveness/readiness 分级。
 */
@Slf4j
@RestController
@RequestMapping("/api/health")
public class HealthController {

    /** MySQL */
    private final JdbcTemplate jdbcTemplate;

    /** Redis 连接工厂 */
    private final RedisConnectionFactory redisConnectionFactory;

    /** Milvus 客户端 */
    private final MilvusClientV2 milvusClient;

    /** Milvus 配置 */
    private final MilvusProperties milvusProps;

    /** MinIO 客户端 */
    private final MinioClient minioClient;

    /** MinIO 配置 */
    private final MinioProperties minioProps;

    /** WebClient（探活 Ollama） */
    private final WebClient webClient;

    /** LLM 配置 */
    private final LlmProperties llmProps;

    /**
     * Spring 构造注入。
     */
    public HealthController(JdbcTemplate jdbcTemplate,
                            RedisConnectionFactory redisConnectionFactory,
                            MilvusClientV2 milvusClient,
                            MilvusProperties milvusProps,
                            MinioClient minioClient,
                            MinioProperties minioProps,
                            WebClient.Builder webClientBuilder,
                            LlmProperties llmProps) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisConnectionFactory = redisConnectionFactory;
        this.milvusClient = milvusClient;
        this.milvusProps = milvusProps;
        this.minioClient = minioClient;
        this.minioProps = minioProps;
        this.webClient = webClientBuilder.build();
        this.llmProps = llmProps;
    }

    /**
     * 汇总五项依赖状态。
     *
     * @return { status, services:{ mysql,redis,milvus,minio,ollama } }
     */
    @GetMapping
    public ApiResponse<Map<String, Object>> health() {
        Map<String, String> services = new LinkedHashMap<>();
        services.put("mysql", checkMysql());
        services.put("redis", checkRedis());
        services.put("milvus", checkMilvus());
        services.put("minio", checkMinio());
        services.put("ollama", checkOllama());

        boolean allUp = services.values().stream().allMatch("UP"::equals);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", allUp ? "UP" : "DEGRADED");
        data.put("services", services);
        return ApiResponse.ok(data);
    }

    /**
     * MySQL：SELECT 1。
     *
     * @return UP/DOWN
     */
    private String checkMysql() {
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return "UP";
        } catch (Exception e) {
            return "DOWN";
        }
    }

    /**
     * Redis：PING。
     *
     * @return UP/DOWN
     */
    private String checkRedis() {
        try (RedisConnection conn = redisConnectionFactory.getConnection()) {
            String pong = conn.ping();
            return "PONG".equalsIgnoreCase(pong) ? "UP" : "DOWN";
        } catch (Exception e) {
            return "DOWN";
        }
    }

    /**
     * Milvus：hasCollection。
     *
     * @return UP/DOWN
     */
    private String checkMilvus() {
        try {
            milvusClient.hasCollection(HasCollectionReq.builder()
                    .collectionName(milvusProps.getCollection()).build());
            return "UP";
        } catch (Exception e) {
            return "DOWN";
        }
    }

    /**
     * MinIO：bucketExists。
     *
     * @return UP/DOWN
     */
    private String checkMinio() {
        try {
            minioClient.bucketExists(BucketExistsArgs.builder().bucket(minioProps.getBucket()).build());
            return "UP";
        } catch (Exception e) {
            return "DOWN";
        }
    }

    /**
     * Ollama：GET {base-url}/models（OpenAI 兼容模型列表）。
     *
     * @return UP/DOWN
     */
    private String checkOllama() {
        try {
            Object resp = webClient.get()
                    .uri(llmProps.getBaseUrl() + "/models")
                    .retrieve()
                    .bodyToMono(Object.class)
                    .block(java.time.Duration.ofSeconds(5));
            return resp != null ? "UP" : "DOWN";
        } catch (Exception e) {
            return "DOWN";
        }
    }
}
