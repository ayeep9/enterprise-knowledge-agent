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
 * 挖掘配置环境后置处理器 MiningEnvironmentPostProcessor（P29，交付物 5）
 * ----------------------------------------------------------------------------
 * 与 P20/P21/P22/P23 同构：
 *   1. 显式环境变量 RAG_MINING_* 以 addFirst 强制覆盖（容器/CI 兜底）；
 *   2. 未设置时以 addLast 补默认值，绝不压住 Nacos 显式配置，保证门禁⑥
 *      「挖掘阈值/开关/冷却期免重启生效」。
 *
 * order = HIGHEST_PRECEDENCE + 44：晚于 P23 Evaluation(+40)。
 * ============================================================================
 */
public class MiningEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String PREFIX = "rag.mining.";

    static final String ENV_SOURCE_NAME = "miningEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "miningDefaults";

    /** 环境变量 → 配置键。 */
    private static final String[][] MAPPING = {
            {"RAG_MINING_ENABLED", "enabled"},
            {"RAG_MINING_WINDOW_HOURS", "window-hours"},
            {"RAG_MINING_MAX_SAMPLES", "max-samples"},
            {"RAG_MINING_LOW_SCORE_THRESHOLD", "low-score-threshold"},
            {"RAG_MINING_MIN_RECALL_CHUNKS", "min-recall-chunks"},
            {"RAG_MINING_AB_DIVERGENCE_DELTA", "ab-divergence-delta"},
            {"RAG_MINING_AB_MIN_GROUP_SIZE", "ab-min-group-size"},
            {"RAG_MINING_AUTO_MINE_ENABLED", "auto-mine-enabled"},
            {"RAG_MINING_AUTO_MINE_INTERVAL_MINUTES", "auto-mine-interval-minutes"},
            {"RAG_MINING_REINDEX_ENABLED", "reindex-enabled"},
            {"RAG_MINING_REINDEX_BAD_RATE_THRESHOLD", "reindex-bad-rate-threshold"},
            {"RAG_MINING_REINDEX_MIN_HARD_CASES", "reindex-min-hard-cases"},
            {"RAG_MINING_REINDEX_MIN_SAMPLES", "reindex-min-samples"},
            {"RAG_MINING_REINDEX_COOLDOWN_HOURS", "reindex-cooldown-hours"},
            {"RAG_MINING_REINDEX_MAX_DOCS", "reindex-max-docs"},
            {"RAG_MINING_EXPORT_ENABLED", "export-enabled"},
            {"RAG_MINING_EXPORT_MAX_ROWS", "export-max-rows"},
            {"RAG_MINING_METRICS_ENABLED", "metrics-enabled"},
            {"RAG_MINING_AUDIT_ENABLED", "audit-enabled"}
    };

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        for (String[] pair : MAPPING) {
            String value = environment.getProperty(pair[0]);
            if (value == null) {
                value = System.getenv(pair[0]);
            }
            if (value != null && !value.isBlank()) {
                overrides.put(PREFIX + pair[1], value);
            }
        }
        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, overrides));
        }
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put(PREFIX + "enabled", "true");
        defaults.put(PREFIX + "window-hours", "24");
        defaults.put(PREFIX + "auto-mine-interval-minutes", "60");
        defaults.put(PREFIX + "reindex-enabled", "true");
        defaults.put(PREFIX + "export-enabled", "true");
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE_NAME, defaults));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 44;
    }
}
