package com.rag.gateway.ops;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * P32 部署与生命周期配置 DeployProperties（prefix = rag.deploy）
 * ----------------------------------------------------------------------------
 * 所有开关默认开启；关闭后完全回退 P31 基线行为：
 *   rag.deploy.startup-check.enabled=false   → 不做启动自检（探针仍可单独使用）
 *   rag.deploy.graceful-shutdown.enabled=false → 停机直接走 Spring 默认流程
 * ============================================================================
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.deploy")
public class DeployProperties {

    /** 启动自检。 */
    private StartupCheck startupCheck = new StartupCheck();

    /** 优雅停机。 */
    private GracefulShutdown gracefulShutdown = new GracefulShutdown();

    /** 依赖连通性探测参数。 */
    private Dependency dependency = new Dependency();

    @Data
    public static class StartupCheck {
        /** 总开关。 */
        private boolean enabled = true;
        /** 自检失败是否阻止启动（Flyway 版本不一致始终阻止）。 */
        private boolean failFast = false;
        /** 单次探测超时（毫秒）。 */
        private long timeoutMs = 3000;
        /** 期望的 Flyway 版本；为空表示只做「无 pending 迁移」校验。 */
        private String flywayExpectedVersion = "";
        /** 数据库不可用是否阻止启动。 */
        private boolean failOnDatabaseDown = false;
        /** P29/D8：Embedding 地址为空时是否阻止启动（默认只告警）。 */
        private boolean failOnEmbeddingMissing = false;
    }

    @Data
    public static class GracefulShutdown {
        /** 总开关。 */
        private boolean enabled = true;
        /** 整体排空超时（秒），超时强制退出。 */
        private int drainTimeoutSeconds = 30;
        /** 单个 SSE 连接推送 close 帧的超时（毫秒）。 */
        private long sseCloseTimeoutMs = 1000;
        /** 等待 MQ 消费者停止的时长（毫秒）。 */
        private long mqStopTimeoutMs = 5000;
        /** 等待 SLO/采样线程池终止的时长（毫秒）。 */
        private long poolTerminateTimeoutMs = 5000;
        /** 停机时是否向 Nacos 主动注销。 */
        private boolean deregister = true;
    }

    @Data
    public static class Dependency {
        /** RabbitMQ AMQP 地址（容器内 rag-rabbitmq:5672，宿主映射端口时改端口）。 */
        private String rabbitHost = "127.0.0.1";
        /** RabbitMQ AMQP 端口（默认 5672，禁用 25672 集群端口）。 */
        private int rabbitPort = 5672;
        /** Nacos 地址（host:port），默认取 spring.cloud.nacos.server-addr。 */
        private String nacosAddr = "";
        /** 中间件探测结果缓存时间（毫秒）。 */
        private long cacheTtlMs = 5000;
        /** P29/D6：readiness 聚合探测总预算（毫秒），超时立即 DOWN。 */
        private long probeTimeoutMs = 2500;
    }
}
