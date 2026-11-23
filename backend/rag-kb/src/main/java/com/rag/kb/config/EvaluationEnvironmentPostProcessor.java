package com.rag.kb.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 评估配置环境后置处理器 EvaluationEnvironmentPostProcessor（P23，交付物 4）
 * ----------------------------------------------------------------------------
 * 与 P20/P21/P22 同构：
 *   1. 显式环境变量 RAG_RETRIEVAL_EVALUATION_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 未设置时以 addLast 补默认值，绝不压住 Nacos 显式配置，保证门禁⑥
 *      「采样比例/开关免重启生效」。
 *
 * order = HIGHEST_PRECEDENCE + 40：晚于 P22 ExperimentEnvironmentPostProcessor(+38)。
 * ============================================================================
 */
public class EvaluationEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 采样总开关。 */
    public static final String ENABLED = "rag.retrieval.evaluation.enabled";
    /** 采样比例。 */
    public static final String SAMPLE_RATE = "rag.retrieval.evaluation.sample-rate";
    /** 单空间样本上限。 */
    public static final String MAX_SAMPLES_PER_KB = "rag.retrieval.evaluation.max-samples-per-kb";
    /** 队列容量。 */
    public static final String QUEUE_SIZE = "rag.retrieval.evaluation.queue-size";
    /** 去重窗口。 */
    public static final String DEDUP_WINDOW_SECONDS = "rag.retrieval.evaluation.dedup-window-seconds";
    /** 分页上限。 */
    public static final String MAX_PAGE_SIZE = "rag.retrieval.evaluation.max-page-size";
    /** 导出行数。 */
    public static final String EXPORT_MAX_ROWS = "rag.retrieval.evaluation.export-max-rows";
    /** 标注开关。 */
    public static final String ANNOTATION_ENABLED = "rag.retrieval.evaluation.annotation-enabled";
    /** 审计开关。 */
    public static final String AUDIT_ENABLED = "rag.retrieval.evaluation.audit-enabled";
    /** 指标开关。 */
    public static final String METRICS_ENABLED = "rag.retrieval.evaluation.metrics-enabled";

    /** 环境变量名。 */
    static final String ENV_ENABLED = "RAG_RETRIEVAL_EVALUATION_ENABLED";
    static final String ENV_SAMPLE_RATE = "RAG_RETRIEVAL_EVALUATION_SAMPLE_RATE";
    static final String ENV_MAX_SAMPLES_PER_KB = "RAG_RETRIEVAL_EVALUATION_MAX_SAMPLES_PER_KB";
    static final String ENV_QUEUE_SIZE = "RAG_RETRIEVAL_EVALUATION_QUEUE_SIZE";
    static final String ENV_DEDUP_WINDOW = "RAG_RETRIEVAL_EVALUATION_DEDUP_WINDOW_SECONDS";
    static final String ENV_MAX_PAGE_SIZE = "RAG_RETRIEVAL_EVALUATION_MAX_PAGE_SIZE";
    static final String ENV_EXPORT_MAX_ROWS = "RAG_RETRIEVAL_EVALUATION_EXPORT_MAX_ROWS";
    static final String ENV_ANNOTATION_ENABLED = "RAG_RETRIEVAL_EVALUATION_ANNOTATION_ENABLED";
    static final String ENV_AUDIT_ENABLED = "RAG_RETRIEVAL_EVALUATION_AUDIT_ENABLED";
    static final String ENV_METRICS_ENABLED = "RAG_RETRIEVAL_EVALUATION_METRICS_ENABLED";

    /** 属性源名（强制覆盖 / 默认值）。 */
    static final String ENV_SOURCE_NAME = "retrievalEvaluationEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "retrievalEvaluationDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        putIfPresent(environment, overrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, overrides, SAMPLE_RATE, ENV_SAMPLE_RATE);
        putIfPresent(environment, overrides, MAX_SAMPLES_PER_KB, ENV_MAX_SAMPLES_PER_KB);
        putIfPresent(environment, overrides, QUEUE_SIZE, ENV_QUEUE_SIZE);
        putIfPresent(environment, overrides, DEDUP_WINDOW_SECONDS, ENV_DEDUP_WINDOW);
        putIfPresent(environment, overrides, MAX_PAGE_SIZE, ENV_MAX_PAGE_SIZE);
        putIfPresent(environment, overrides, EXPORT_MAX_ROWS, ENV_EXPORT_MAX_ROWS);
        putIfPresent(environment, overrides, ANNOTATION_ENABLED, ENV_ANNOTATION_ENABLED);
        putIfPresent(environment, overrides, AUDIT_ENABLED, ENV_AUDIT_ENABLED);
        putIfPresent(environment, overrides, METRICS_ENABLED, ENV_METRICS_ENABLED);
        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, overrides));
        }
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put(ENABLED, "false");
        defaults.put(SAMPLE_RATE, "0.1");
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
        return Ordered.HIGHEST_PRECEDENCE + 40;
    }
}
