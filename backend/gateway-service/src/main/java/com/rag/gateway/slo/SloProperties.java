package com.rag.gateway.slo;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * ============================================================================
 * SLO 配置 SloProperties（P31）
 * ----------------------------------------------------------------------------
 * 绑定 rag.slo.*，由 SloConfigRefresher 在 Nacos 变更后重新绑定（无需重启）。
 * 维度阈值采用「基础值 + 覆盖值」合并：engine < tenant < kb < model，
 * 越具体优先级越高；未配置的字段沿用上一级。
 * ============================================================================
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.slo")
public class SloProperties {

    /** 总开关：关闭后网关不拦截、不隔离线程池、不采样，行为回到 P30 基线。 */
    private boolean enabled = true;

    /** 滑动统计窗口（秒）。 */
    private int windowSeconds = 60;

    /** 慢请求阈值（毫秒），超过即计入慢请求并登记慢查询。 */
    private int slowThresholdMs = 800;

    /** 告警评估最少样本数。 */
    private int minSamples = 5;

    /** 同一维度同一规则的告警冷却（秒）。 */
    private int alertCooldownSeconds = 60;

    /** SLO 告警评估开关（关闭后不再开单，采集与拦截不受影响）。 */
    private boolean alertEnabled = true;

    /** 慢请求占比告警阈值（0~1）。 */
    private double slowRatioThreshold = 0.3;

    /** 看板地址（工单详情引用）。 */
    private String dashboardUrl = "/index.html#slo";

    /** 基础阈值。 */
    private Threshold defaults = new Threshold();

    /** 引擎维度覆盖：spring-ai-alibaba / self-built。 */
    private Map<String, Threshold> engines = new LinkedHashMap<>();

    /** 租户维度覆盖。 */
    private Map<String, Threshold> tenants = new LinkedHashMap<>();

    /** 知识库/空间维度覆盖（key 为 kbId 字符串）。 */
    private Map<String, Threshold> kbs = new LinkedHashMap<>();

    /** 模型维度覆盖（key 为 modelId）。 */
    private Map<String, Threshold> models = new LinkedHashMap<>();

    /** 线程池隔离参数。 */
    private Pool pool = new Pool();

    /** 热点 Key 检测参数。 */
    private Hotkey hotkey = new Hotkey();

    /** 慢查询采样参数（rag.slo.slow-sample.*，与回滚口令一致）。 */
    private Sample slowSample = new Sample();

    /** 优先级调度参数。 */
    private Priority priority = new Priority();

    /** 单维度阈值（全部可空，空表示沿用上一级）。 */
    @Data
    public static class Threshold {
        /** P95 耗时阈值（毫秒）。 */
        private Integer p95Ms;
        /** P99 耗时阈值（毫秒）。 */
        private Integer p99Ms;
        /** 错误率阈值（0~1）。 */
        private Double errorRate;
        /** 单租户 QPS 上限。 */
        private Integer qps;
        /** 慢请求阈值（毫秒），覆盖全局 slow-threshold-ms。 */
        private Integer slowMs;
    }

    /** 快慢线程池配置。 */
    @Data
    public static class Pool {
        /** 线程池隔离开关。 */
        private boolean enabled = true;
        /** 正常池并发度。 */
        private int normalConcurrency = 32;
        /** 慢查询池并发度。 */
        private int slowConcurrency = 4;
        /** 每池排队上限。 */
        private int queueCapacity = 200;
        /** 空闲线程存活秒数。 */
        private int keepAliveSeconds = 60;
        /** 单请求在池内最长等待（毫秒）。 */
        private int timeoutMs = 120000;
    }

    /** 热点检测配置。 */
    @Data
    public static class Hotkey {
        /** 热点检测开关。 */
        private boolean enabled = true;
        /** 窗口内触发次数阈值。 */
        private int threshold = 20;
        /** 本地滑动窗口（秒）。 */
        private int windowSeconds = 60;
        /** 热点标记保留（秒）。 */
        private int ttlSeconds = 300;
        /** 是否允许缓存兜底（旁路返回上次成功回复）。 */
        private boolean bypassEnabled = true;
        /** 兜底缓存保留（秒）。 */
        private int bypassTtlSeconds = 60;
        /** 是否叠加 Redis 计数（多实例共享，默认开，Redis 异常自动忽略）。 */
        private boolean redisEnabled = true;
    }

    /** 慢查询采样配置。 */
    @Data
    public static class Sample {
        /** 采样开关。 */
        private boolean enabled = true;
        /** 采样阈值（毫秒）。 */
        private int thresholdMs = 800;
        /** 栈快照最大字符数。 */
        private int maxStackChars = 2000;
        /** 采样队列长度（满则丢弃，绝不阻塞业务线程）。 */
        private int queueCapacity = 200;
    }

    /** 优先级配置。 */
    @Data
    public static class Priority {
        /** 优先级调度开关。 */
        private boolean enabled = true;
    }
}