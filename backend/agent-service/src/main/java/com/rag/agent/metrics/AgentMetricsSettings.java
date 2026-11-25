package com.rag.agent.metrics;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 指标灰度开关 AgentMetricsSettings（P27 交付物 1 的配置面）
 * ----------------------------------------------------------------------------
 * 为什么每次调用都读 Environment：
 *   Nacos 配置刷新只更新 Environment 属性源、不重建 Bean；门面/切面每次实时读取，
 *   即可实现「Nacos 改 rag.agent.metrics.enabled → 下一个请求起停止/恢复埋点」，
 *   与 P26 的 AgentEngineSettings 同一套路（门禁② 热生效）。
 *
 * 配置项（前缀 rag.agent.metrics.）：
 *   enabled                 总开关，默认 true；false = 不注册 meter、不记窗口样本（零开销）
 *   alert-enabled           指标告警评估开关，默认 true
 *   window-seconds          内存滑动窗口长度（秒），默认 300
 *   min-samples             触发告警的最小样本量，默认 5
 *   error-rate-threshold    错误率阈值（0~1），默认 0.2
 *   p95-threshold-ms        P95 延迟阈值（毫秒），默认 5000
 *   evaluate-interval-ms    评估周期（毫秒），默认 30000
 *   alert-cooldown-seconds  同规则同引擎告警冷却（秒），默认 300，防止工单风暴
 *   dashboard-url           工单 links.dashboard 指向的 Grafana 看板地址
 * ============================================================================
 */
@Component
public class AgentMetricsSettings {

    /** 配置前缀。 */
    public static final String PREFIX = "rag.agent.metrics.";

    /** 默认看板地址（Grafana 预置看板 UID）。 */
    public static final String DEFAULT_DASHBOARD_URL = "/grafana/d/rag-agent-dual-engine";

    private final Environment environment;

    public AgentMetricsSettings(Environment environment) {
        this.environment = environment;
    }

    /** 指标总开关（rag.agent.metrics.enabled，默认 true）。 */
    public boolean enabled() {
        return bool("enabled", true);
    }

    /** 告警评估开关（rag.agent.metrics.alert-enabled，默认 true）。 */
    public boolean alertEnabled() {
        return bool("alert-enabled", true);
    }

    /** 滑动窗口长度（秒），最小 30。 */
    public long windowSeconds() {
        return Math.max(30L, longValue("window-seconds", 300L));
    }

    /** 最小样本量，最小 1。 */
    public int minSamples() {
        return (int) Math.max(1L, longValue("min-samples", 5L));
    }

    /** 错误率阈值（0~1）。 */
    public double errorRateThreshold() {
        double v = doubleValue("error-rate-threshold", 0.2d);
        return Math.max(0d, Math.min(1d, v));
    }

    /** P95 延迟阈值（毫秒），最小 1。 */
    public long p95ThresholdMs() {
        return Math.max(1L, longValue("p95-threshold-ms", 5000L));
    }

    /** 评估周期（毫秒），最小 5000。 */
    public long evaluateIntervalMs() {
        return Math.max(5000L, longValue("evaluate-interval-ms", 30000L));
    }

    /** 同规则同引擎告警冷却（秒），最小 0。 */
    public long alertCooldownSeconds() {
        return Math.max(0L, longValue("alert-cooldown-seconds", 300L));
    }

    /** 看板地址（写入工单 links.dashboard）。 */
    public String dashboardUrl() {
        String v = environment.getProperty(PREFIX + "dashboard-url");
        return v == null || v.isBlank() ? DEFAULT_DASHBOARD_URL : v.trim();
    }

    /** 当前引擎模式（告警评估日志/默认引擎标签用）。 */
    public String engineMode() {
        return environment.getProperty("rag.agent.engine-mode", "spring-ai-alibaba");
    }

    private boolean bool(String key, boolean defaultValue) {
        Boolean v = environment.getProperty(PREFIX + key, Boolean.class);
        return v == null ? defaultValue : v;
    }

    private long longValue(String key, long defaultValue) {
        Long v = environment.getProperty(PREFIX + key, Long.class);
        return v == null ? defaultValue : v;
    }

    private double doubleValue(String key, double defaultValue) {
        Double v = environment.getProperty(PREFIX + key, Double.class);
        return v == null ? defaultValue : v;
    }
}
