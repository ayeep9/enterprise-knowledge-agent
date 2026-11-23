package com.rag.rag.retrieve.strategy.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 融合策略环境后置处理器 RetrievalFusionEnvironmentPostProcessor（P21）
 * ----------------------------------------------------------------------------
 * 只做一件事：把 `RAG_RETRIEVAL_FUSION_*` 环境变量映射为 `rag.retrieval.fusion.*` 属性，
 * 以 addFirst 写入（环境变量=部署期强覆盖，优先级高于 yml 与 Nacos 默认值，
 * 与 P6–P20 的 EPP 约定一致；但**低于**命令行 --key=value）。
 *
 * order = HIGHEST_PRECEDENCE + 36：晚于 Nacos（+5）、Milvus（+20）、Toolkit（+22）、
 * Session（+24）、Stream（+26）、KbSpace（+32）、RetrievalCache（+34），保证属性源顺序稳定。
 * ============================================================================
 */
public class RetrievalFusionEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 属性源名（排障用）。 */
    public static final String SOURCE_NAME = "retrievalFusionEnvProperties";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> values = new LinkedHashMap<>();
        put(environment, values, "RAG_RETRIEVAL_FUSION_ENABLED", "rag.retrieval.fusion.enabled");
        put(environment, values, "RAG_RETRIEVAL_FUSION_NAME", "rag.retrieval.fusion.name");
        put(environment, values, "RAG_RETRIEVAL_FUSION_STRATEGY_NAME", "rag.retrieval.fusion.strategy.name");
        put(environment, values, "RAG_RETRIEVAL_FUSION_RRF_K", "rag.retrieval.fusion.rrf-k");
        put(environment, values, "RAG_RETRIEVAL_FUSION_VECTOR_WEIGHT", "rag.retrieval.fusion.vector-weight");
        put(environment, values, "RAG_RETRIEVAL_FUSION_BM25_WEIGHT", "rag.retrieval.fusion.bm25-weight");
        put(environment, values, "RAG_RETRIEVAL_FUSION_NORMALIZE", "rag.retrieval.fusion.normalize");
        put(environment, values, "RAG_RETRIEVAL_FUSION_ENABLED_STRATEGIES",
                "rag.retrieval.fusion.enabled-strategies");
        put(environment, values, "RAG_RETRIEVAL_FUSION_METRICS_ENABLED", "rag.retrieval.fusion.metrics-enabled");
        if (!values.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, values));
        }
    }

    private static void put(ConfigurableEnvironment environment, Map<String, Object> values,
                            String envKey, String propertyKey) {
        String v = environment.getProperty(envKey);
        if (v != null && !v.isBlank()) {
            values.put(propertyKey, v.trim());
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 36;
    }
}
