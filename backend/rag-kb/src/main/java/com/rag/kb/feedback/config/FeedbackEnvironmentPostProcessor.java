package com.rag.kb.feedback.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 反馈配置环境后置处理器 FeedbackEnvironmentPostProcessor（P24，交付物 3）
 * ----------------------------------------------------------------------------
 * 与 P20/P21/P22/P23 同构：
 *   1. 显式环境变量 RAG_RETRIEVAL_FEEDBACK_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 未设置时以 addLast 补默认值（enabled=true / reflow-enabled=true），
 *      绝不压住 Nacos 显式配置，保证门禁⑥「开关/上限/去重窗口免重启生效」。
 *
 * order = HIGHEST_PRECEDENCE + 42：晚于 P23 EvaluationEnvironmentPostProcessor(+40)
 * 与 P21 Fusion(+36) / P22 Experiment(+38)。
 * ============================================================================
 */
public class FeedbackEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 反馈总开关。 */
    public static final String ENABLED = "rag.retrieval.feedback.enabled";
    /** 回流开关。 */
    public static final String REFLOW_ENABLED = "rag.retrieval.feedback.reflow-enabled";
    /** 去重窗口（秒）。 */
    public static final String DEDUPE_WINDOW_SECONDS = "rag.retrieval.feedback.dedupe-window-seconds";
    /** 单空间每日回流上限。 */
    public static final String DAILY_LIMIT = "rag.retrieval.feedback.daily-reflow-limit-per-kb";
    /** 队列容量。 */
    public static final String QUEUE_SIZE = "rag.retrieval.feedback.queue-size";
    /** 最大重试次数。 */
    public static final String MAX_RETRIES = "rag.retrieval.feedback.max-retries";
    /** 重试间隔。 */
    public static final String RETRY_BACKOFF_MS = "rag.retrieval.feedback.retry-backoff-ms";
    /** 仅 EDITOR 回流。 */
    public static final String EDITOR_REFLOW_ONLY = "rag.retrieval.feedback.editor-reflow-only";
    /** 备注长度。 */
    public static final String MAX_REMARK_LENGTH = "rag.retrieval.feedback.max-remark-length";
    /** 审计开关。 */
    public static final String AUDIT_ENABLED = "rag.retrieval.feedback.audit-enabled";
    /** 指标开关。 */
    public static final String METRICS_ENABLED = "rag.retrieval.feedback.metrics-enabled";

    /** 环境变量名。 */
    static final String ENV_ENABLED = "RAG_RETRIEVAL_FEEDBACK_ENABLED";
    static final String ENV_REFLOW_ENABLED = "RAG_RETRIEVAL_FEEDBACK_REFLOW_ENABLED";
    static final String ENV_DEDUPE_WINDOW = "RAG_RETRIEVAL_FEEDBACK_DEDUPE_WINDOW_SECONDS";
    static final String ENV_DAILY_LIMIT = "RAG_RETRIEVAL_FEEDBACK_DAILY_REFLOW_LIMIT_PER_KB";
    static final String ENV_QUEUE_SIZE = "RAG_RETRIEVAL_FEEDBACK_QUEUE_SIZE";
    static final String ENV_MAX_RETRIES = "RAG_RETRIEVAL_FEEDBACK_MAX_RETRIES";
    static final String ENV_RETRY_BACKOFF = "RAG_RETRIEVAL_FEEDBACK_RETRY_BACKOFF_MS";
    static final String ENV_EDITOR_REFLOW_ONLY = "RAG_RETRIEVAL_FEEDBACK_EDITOR_REFLOW_ONLY";
    static final String ENV_MAX_REMARK_LENGTH = "RAG_RETRIEVAL_FEEDBACK_MAX_REMARK_LENGTH";
    static final String ENV_AUDIT_ENABLED = "RAG_RETRIEVAL_FEEDBACK_AUDIT_ENABLED";
    static final String ENV_METRICS_ENABLED = "RAG_RETRIEVAL_FEEDBACK_METRICS_ENABLED";

    /** 属性源名。 */
    static final String ENV_SOURCE_NAME = "retrievalFeedbackEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "retrievalFeedbackDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        putIfPresent(environment, overrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, overrides, REFLOW_ENABLED, ENV_REFLOW_ENABLED);
        putIfPresent(environment, overrides, DEDUPE_WINDOW_SECONDS, ENV_DEDUPE_WINDOW);
        putIfPresent(environment, overrides, DAILY_LIMIT, ENV_DAILY_LIMIT);
        putIfPresent(environment, overrides, QUEUE_SIZE, ENV_QUEUE_SIZE);
        putIfPresent(environment, overrides, MAX_RETRIES, ENV_MAX_RETRIES);
        putIfPresent(environment, overrides, RETRY_BACKOFF_MS, ENV_RETRY_BACKOFF);
        putIfPresent(environment, overrides, EDITOR_REFLOW_ONLY, ENV_EDITOR_REFLOW_ONLY);
        putIfPresent(environment, overrides, MAX_REMARK_LENGTH, ENV_MAX_REMARK_LENGTH);
        putIfPresent(environment, overrides, AUDIT_ENABLED, ENV_AUDIT_ENABLED);
        putIfPresent(environment, overrides, METRICS_ENABLED, ENV_METRICS_ENABLED);
        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, overrides));
        }
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put(ENABLED, "true");
        defaults.put(REFLOW_ENABLED, "true");
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE_NAME, defaults));
    }

    private void putIfPresent(ConfigurableEnvironment environment, Map<String, Object> target,
                              String key, String envName) {
        String value = environment.getProperty(envName);
        if (value == null) {
            value = System.getenv(envName);
        }
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 42;
    }
}
