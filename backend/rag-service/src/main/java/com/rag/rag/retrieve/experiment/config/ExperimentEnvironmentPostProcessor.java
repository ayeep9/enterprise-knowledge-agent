package com.rag.rag.retrieve.experiment.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 实验环境变量后置处理器 ExperimentEnvironmentPostProcessor（P22 交付物 4）
 * ----------------------------------------------------------------------------
 * 与 P6 Nacos / P7 Milvus / P21 融合同一套“环境变量显式覆盖”模式：
 *   RAG_RETRIEVAL_EXPERIMENT_ENABLED        → rag.retrieval.experiment.enabled
 *   RAG_RETRIEVAL_EXPERIMENT_BUCKET_BY      → rag.retrieval.experiment.bucket-by
 *   RAG_RETRIEVAL_EXPERIMENT_METRICS_ENABLED→ rag.retrieval.experiment.metrics-enabled
 *   RAG_RETRIEVAL_EXPERIMENT_AUDIT_ENABLED  → rag.retrieval.experiment.audit-enabled
 *   RAG_RETRIEVAL_EXPERIMENT_MAX_VARIANTS   → rag.retrieval.experiment.max-variants
 *
 * 仅当环境变量**实际存在**时才 addFirst（否则会用一个空属性源压住 Nacos，
 * 让实验列表永远读不到）。order = HIGHEST_PRECEDENCE + 38，晚于 P21 的 +36。
 * ============================================================================
 */
public class ExperimentEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 早于 ConfigData（+10），晚于 P21 融合 EPP（+36）。 */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 38;

    /** 属性源名（排在最前，覆盖 yml/Nacos 的同名键）。 */
    static final String SOURCE_NAME = "retrievalExperimentEnvProperties";

    static final String PREFIX = "rag.retrieval.experiment.";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> values = new LinkedHashMap<>();
        put(environment, values, "RAG_RETRIEVAL_EXPERIMENT_ENABLED", PREFIX + "enabled");
        put(environment, values, "RAG_RETRIEVAL_EXPERIMENT_BUCKET_BY", PREFIX + "bucket-by");
        put(environment, values, "RAG_RETRIEVAL_EXPERIMENT_METRICS_ENABLED", PREFIX + "metrics-enabled");
        put(environment, values, "RAG_RETRIEVAL_EXPERIMENT_AUDIT_ENABLED", PREFIX + "audit-enabled");
        put(environment, values, "RAG_RETRIEVAL_EXPERIMENT_MAX_VARIANTS", PREFIX + "max-variants");
        if (values.isEmpty()) {
            return;
        }
        environment.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, values));
    }

    private void put(ConfigurableEnvironment environment, Map<String, Object> values,
                     String envKey, String propertyKey) {
        String raw = environment.getProperty(envKey);
        if (raw != null && !raw.isBlank()) {
            values.put(propertyKey, raw.trim());
        }
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
