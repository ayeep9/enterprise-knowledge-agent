package com.rag.kb.diagnose.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 诊断配置环境后置处理器 DiagnoseEnvironmentPostProcessor（P25 交付物 8）
 * ----------------------------------------------------------------------------
 * 与 P20~P24 同构：
 *   1. 显式环境变量 RAG_DIAGNOSE_* / RAG_ALARM_PUSH_* 以 addFirst 强制覆盖；
 *   2. 未设置时以 addLast 补默认值，绝不压住 Nacos 显式配置（门禁⑤ 热刷新）。
 * order = HIGHEST_PRECEDENCE + 42：晚于 P23 Evaluation(+40) / P24 Feedback(+41)。
 * ============================================================================
 */
public class DiagnoseEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 诊断总开关。 */
    public static final String ENABLED = "rag.diagnose.enabled";
    /** 统计窗口。 */
    public static final String WINDOW_MINUTES = "rag.diagnose.window-minutes";
    /** 去噪窗口。 */
    public static final String DEDUPE_SECONDS = "rag.diagnose.dedupe-seconds";
    /** OPEN 工单上限。 */
    public static final String MAX_OPEN_TICKETS = "rag.diagnose.max-open-tickets";
    /** P95 阈值。 */
    public static final String P95_LATENCY_MS = "rag.diagnose.p95-latency-ms";
    /** 低召回占比。 */
    public static final String LOW_RECALL_RATIO = "rag.diagnose.low-recall-ratio";
    /** 负反馈占比。 */
    public static final String NEG_FEEDBACK_RATIO = "rag.diagnose.neg-feedback-ratio";
    /** 缓存命中率下限。 */
    public static final String CACHE_HIT_RATE_FLOOR = "rag.diagnose.cache-hit-rate-floor";
    /** 审计开关。 */
    public static final String AUDIT_ENABLED = "rag.diagnose.audit-enabled";
    /** 指标开关。 */
    public static final String METRICS_ENABLED = "rag.diagnose.metrics-enabled";

    /** 推送总开关。 */
    public static final String PUSH_ENABLED = "rag.alarm.push.enabled";
    /** 日志渠道。 */
    public static final String PUSH_LOG_ENABLED = "rag.alarm.push.log-enabled";
    /** Webhook 渠道。 */
    public static final String PUSH_WEBHOOK_ENABLED = "rag.alarm.push.webhook-enabled";
    /** Webhook 地址。 */
    public static final String PUSH_WEBHOOK_URL = "rag.alarm.push.webhook-url";
    /** Webhook 超时。 */
    public static final String PUSH_TIMEOUT_MS = "rag.alarm.push.timeout-ms";

    /** 覆盖属性源名。 */
    static final String ENV_SOURCE_NAME = "diagnoseEnvOverrides";

    /** 默认属性源名。 */
    static final String DEFAULT_SOURCE_NAME = "diagnoseDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        putEnv(environment, overrides, "RAG_DIAGNOSE_ENABLED", ENABLED);
        putEnv(environment, overrides, "RAG_DIAGNOSE_WINDOW_MINUTES", WINDOW_MINUTES);
        putEnv(environment, overrides, "RAG_DIAGNOSE_DEDUPE_SECONDS", DEDUPE_SECONDS);
        putEnv(environment, overrides, "RAG_DIAGNOSE_MAX_OPEN_TICKETS", MAX_OPEN_TICKETS);
        putEnv(environment, overrides, "RAG_DIAGNOSE_P95_LATENCY_MS", P95_LATENCY_MS);
        putEnv(environment, overrides, "RAG_DIAGNOSE_LOW_RECALL_RATIO", LOW_RECALL_RATIO);
        putEnv(environment, overrides, "RAG_DIAGNOSE_NEG_FEEDBACK_RATIO", NEG_FEEDBACK_RATIO);
        putEnv(environment, overrides, "RAG_DIAGNOSE_CACHE_HIT_RATE_FLOOR", CACHE_HIT_RATE_FLOOR);
        putEnv(environment, overrides, "RAG_DIAGNOSE_AUDIT_ENABLED", AUDIT_ENABLED);
        putEnv(environment, overrides, "RAG_DIAGNOSE_METRICS_ENABLED", METRICS_ENABLED);
        putEnv(environment, overrides, "RAG_ALARM_PUSH_ENABLED", PUSH_ENABLED);
        putEnv(environment, overrides, "RAG_ALARM_PUSH_LOG_ENABLED", PUSH_LOG_ENABLED);
        putEnv(environment, overrides, "RAG_ALARM_PUSH_WEBHOOK_ENABLED", PUSH_WEBHOOK_ENABLED);
        putEnv(environment, overrides, "RAG_ALARM_PUSH_WEBHOOK_URL", PUSH_WEBHOOK_URL);
        putEnv(environment, overrides, "RAG_ALARM_PUSH_TIMEOUT_MS", PUSH_TIMEOUT_MS);
        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, overrides));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put(ENABLED, "false");
        defaults.put(WINDOW_MINUTES, "5");
        defaults.put(DEDUPE_SECONDS, "60");
        defaults.put(MAX_OPEN_TICKETS, "50");
        defaults.put(P95_LATENCY_MS, "5000");
        defaults.put(LOW_RECALL_RATIO, "0.5");
        defaults.put(NEG_FEEDBACK_RATIO, "0.15");
        defaults.put(CACHE_HIT_RATE_FLOOR, "0.2");
        defaults.put(AUDIT_ENABLED, "true");
        defaults.put(METRICS_ENABLED, "true");
        defaults.put(PUSH_ENABLED, "false");
        defaults.put(PUSH_LOG_ENABLED, "true");
        defaults.put(PUSH_WEBHOOK_ENABLED, "false");
        defaults.put(PUSH_WEBHOOK_URL, "");
        defaults.put(PUSH_TIMEOUT_MS, "3000");
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE_NAME, defaults));
    }

    private void putEnv(ConfigurableEnvironment environment, Map<String, Object> target,
                        String envName, String property) {
        String value = environment.getProperty(envName);
        if (value != null && !value.isBlank()) {
            target.put(property, value);
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 42;
    }
}
