package com.rag.gateway.ops;

import com.rag.rag.config.MilvusProperties;
import com.rag.rag.config.MinioProperties;
import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * ============================================================================
 * P32 依赖连通性探测器 DependencyProber
 * ----------------------------------------------------------------------------
 * 与 /api/health 的区别：探测结果面向「启动自检 / readiness」，支持超时、
 * 配置合法性校验与 Flyway 版本一致性校验；单个依赖失败不影响其他项。
 *
 * 未装配的客户端（例如关闭 Milvus）以 DOWN + detail=客户端未装配 记录，
 * 由 StartupPreCheckService 依据开关决定是否阻止就绪。
 * ============================================================================
 */
@Slf4j
@Component
public class DependencyProber {

    private final ObjectProvider<JdbcTemplate> jdbcTemplate;
    private final ObjectProvider<RedisConnectionFactory> redisFactory;
    private final ObjectProvider<MilvusClientV2> milvusClient;
    private final ObjectProvider<MilvusProperties> milvusProps;
    private final ObjectProvider<MinioClient> minioClient;
    private final ObjectProvider<MinioProperties> minioProps;
    private final DeployProperties props;
    private final Environment environment;

    public DependencyProber(ObjectProvider<JdbcTemplate> jdbcTemplate,
                            ObjectProvider<RedisConnectionFactory> redisFactory,
                            ObjectProvider<MilvusClientV2> milvusClient,
                            ObjectProvider<MilvusProperties> milvusProps,
                            ObjectProvider<MinioClient> minioClient,
                            ObjectProvider<MinioProperties> minioProps,
                            DeployProperties props,
                            Environment environment) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisFactory = redisFactory;
        this.milvusClient = milvusClient;
        this.milvusProps = milvusProps;
        this.minioClient = minioClient;
        this.minioProps = minioProps;
        this.props = props;
        this.environment = environment;
    }

    /**
     * 探测全部中间件依赖（顺序固定，便于报告阅读）。
     *
     * @return 探测结果列表
     */
    public List<ProbeResult> probeAll() {
        List<ProbeResult> results = new ArrayList<>();
        results.add(probe("mysql", this::probeMysql));
        results.add(probe("redis", this::probeRedis));
        results.add(probe("milvus", this::probeMilvus));
        results.add(probe("minio", this::probeMinio));
        results.add(probe("rabbitmq", this::probeRabbit));
        results.add(probe("nacos", this::probeNacos));
        results.add(flywayCheck());
        results.add(configCheck());
        return results;
    }

    private ProbeResult probe(String name, ThrowingSupplier<String> action) {
        long start = System.nanoTime();
        try {
            String detail = action.get();
            return ProbeResult.up(name, elapsed(start), detail);
        } catch (Exception ex) {
            log.debug("[deploy] 依赖探测失败 name={} err={}: {}", name, ex.getClass().getSimpleName(), ex.getMessage());
            return ProbeResult.down(name, elapsed(start), ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }

    private String probeMysql() {
        JdbcTemplate jdbc = required(jdbcTemplate.getIfAvailable(), "JdbcTemplate");
        return CompletableFuture.supplyAsync(() -> jdbc.execute((Connection connection) -> {
            DatabaseMetaData meta = connection.getMetaData();
            return meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion();
        })).orTimeout(timeout(), TimeUnit.MILLISECONDS).join();
    }

    private String probeRedis() {
        RedisConnectionFactory factory = required(redisFactory.getIfAvailable(), "RedisConnectionFactory");
        return CompletableFuture.supplyAsync(() -> {
            try (RedisConnection conn = factory.getConnection()) {
                return "PING=" + conn.ping();
            }
        }).orTimeout(timeout(), TimeUnit.MILLISECONDS).join();
    }

    private String probeMilvus() {
        MilvusClientV2 client = required(milvusClient.getIfAvailable(), "MilvusClientV2");
        MilvusProperties mp = milvusProps.getIfAvailable();
        String collection = mp == null ? "rag_chunks" : mp.getCollection();
        return CompletableFuture.supplyAsync(() -> {
            client.hasCollection(HasCollectionReq.builder().collectionName(collection).build());
            return "collection=" + collection;
        }).orTimeout(timeout(), TimeUnit.MILLISECONDS).join();
    }

    private String probeMinio() {
        MinioClient client = required(minioClient.getIfAvailable(), "MinioClient");
        MinioProperties mp = minioProps.getIfAvailable();
        String bucket = mp == null ? "rag-docs" : mp.getBucket();
        return CompletableFuture.supplyAsync(() -> {
            try {
                boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
                return "bucket=" + bucket + " exists=" + exists;
            } catch (Exception ex) {
                throw new IllegalStateException(ex.getMessage(), ex);
            }
        }).orTimeout(timeout(), TimeUnit.MILLISECONDS).join();
    }

    String probeRabbit() {
        DeployProperties.Dependency dep = props.getDependency();
        // P29/D3：优先读取 Spring 注入的连接配置（compose 的 SPRING_RABBITMQ_HOST/PORT），
        // 回退 rag.deploy.dependency.*；端口默认 5672 AMQP，而不是 25672 集群端口。
        String host = environment.getProperty("spring.rabbitmq.host");
        if (host == null || host.isBlank()) {
            host = dep.getRabbitHost();
        }
        int port = parsePort(environment.getProperty("spring.rabbitmq.port"), dep.getRabbitPort());
        return tcp("rabbitmq", host, port);
    }

    private static int parsePort(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private String probeNacos() {
        String addr = props.getDependency().getNacosAddr();
        if (addr == null || addr.isBlank()) {
            addr = environment.getProperty("spring.cloud.nacos.server-addr", "127.0.0.1:18848");
        }
        String host = addr;
        int port = 8848;
        int idx = addr.lastIndexOf(':');
        if (idx > 0) {
            host = addr.substring(0, idx);
            port = Integer.parseInt(addr.substring(idx + 1));
        }
        return tcp("nacos", host, port);
    }

    private String tcp(String name, String host, int port) {
        return CompletableFuture.supplyAsync(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), (int) Math.min(Integer.MAX_VALUE, timeout()));
                return host + ":" + port + " connected";
            } catch (Exception ex) {
                throw new IllegalStateException(name + " " + host + ":" + port + " 不可达: " + ex.getMessage(), ex);
            }
        }).orTimeout(timeout(), TimeUnit.MILLISECONDS).join();
    }

    /**
     * Flyway 版本一致性：库内最新 success 版本 / 当前 Flyway 版本 / pending 数量。
     * 版本不一致或存在 pending 迁移视为失败。
     *
     * @return 探测结果
     */
    public ProbeResult flywayCheck() {
        long start = System.nanoTime();
        try {
            JdbcTemplate jdbc = required(jdbcTemplate.getIfAvailable(), "JdbcTemplate");
            String dbVersion = jdbc.queryForObject(
                    "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank DESC LIMIT 1",
                    String.class);
            Integer pending = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 0", Integer.class);
            String expected = props.getStartupCheck().getFlywayExpectedVersion();
            String normalized = dbVersion == null ? "none" : dbVersion;
            if (expected != null && !expected.isBlank() && !expected.equals(normalized)) {
                return ProbeResult.down("flyway", elapsed(start),
                        "版本不一致 expected=" + expected + " actual=" + normalized);
            }
            if (pending != null && pending > 0) {
                return ProbeResult.down("flyway", elapsed(start), "存在失败迁移 pending=" + pending);
            }
            return ProbeResult.up("flyway", elapsed(start), "version=" + normalized + " pending=0");
        } catch (Exception ex) {
            return ProbeResult.down("flyway", elapsed(start), ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }

    /**
     * 关键配置合法性：缺失或为空即失败。
     *
     * @return 探测结果
     */
    public ProbeResult configCheck() {
        long start = System.nanoTime();
        String[] requiredKeys = {
                "spring.datasource.url",
                "spring.datasource.username",
                "spring.data.redis.host",
                "ai.bridge.model.base-url"
        };
        Set<String> missing = new LinkedHashSet<>();
        for (String key : requiredKeys) {
            String value = environment.getProperty(key);
            if (value == null || value.isBlank()) {
                missing.add(key);
            }
        }
        if (!missing.isEmpty()) {
            return ProbeResult.down("config", elapsed(start), "缺少关键配置: " + String.join(",", missing));
        }
        return ProbeResult.up("config", elapsed(start), "required keys present");
    }

    private long timeout() {
        return Math.max(500L, props.getStartupCheck().getTimeoutMs());
    }

    private static long elapsed(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static <T> T required(T value, String name) {
        if (value == null) {
            throw new IllegalStateException(name + " 未装配");
        }
        return value;
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}
