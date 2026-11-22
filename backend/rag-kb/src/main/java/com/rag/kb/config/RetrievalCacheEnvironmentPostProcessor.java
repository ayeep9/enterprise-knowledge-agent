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
 * 检索缓存环境后置处理器 RetrievalCacheEnvironmentPostProcessor（P20）
 * ----------------------------------------------------------------------------
 * 与 P7/P11/P13/P17/P18/P19 同构：
 *   1. 显式环境变量 AI_KB_RETRIEVAL_CACHE_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 其余键以 addLast 补默认值，绝不压住 Nacos / application.yml 的显式配置，
 *      保证门禁⑥「全局开关、TTL、黑名单、结果阈值免重启生效」。
 *
 * order = HIGHEST_PRECEDENCE + 34：晚于 ConfigDataEnvironmentPostProcessor(+10)
 * 与 P19 KbSpaceEnvironmentPostProcessor(+32)。
 * ============================================================================
 */
public class RetrievalCacheEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 总开关。 */
    public static final String ENABLED = "ai.kb.retrieval.cache.enabled";
    /** L1 开关。 */
    public static final String L1_ENABLED = "ai.kb.retrieval.cache.l1-enabled";
    /** L2 开关。 */
    public static final String L2_ENABLED = "ai.kb.retrieval.cache.l2-enabled";
    /** 是否缓存重排结果。 */
    public static final String CACHE_RERANKED = "ai.kb.retrieval.cache.cache-reranked";
    /** L1 TTL。 */
    public static final String L1_TTL = "ai.kb.retrieval.cache.l1-ttl-seconds";
    /** L2 TTL。 */
    public static final String L2_TTL = "ai.kb.retrieval.cache.l2-ttl-seconds";
    /** key 前缀。 */
    public static final String KEY_PREFIX = "ai.kb.retrieval.cache.key-prefix";
    /** 超大结果集阈值。 */
    public static final String MAX_RESULT_SIZE = "ai.kb.retrieval.cache.max-result-size";
    /** 长 query 阈值。 */
    public static final String LONG_QUERY_MAX_CHARS = "ai.kb.retrieval.cache.long-query-max-chars";
    /** MQ 失效开关。 */
    public static final String MQ_ENABLED = "ai.kb.retrieval.cache.mq-enabled";

    static final String ENV_ENABLED = "AI_KB_RETRIEVAL_CACHE_ENABLED";
    static final String ENV_L1_ENABLED = "AI_KB_RETRIEVAL_CACHE_L1_ENABLED";
    static final String ENV_L2_ENABLED = "AI_KB_RETRIEVAL_CACHE_L2_ENABLED";
    static final String ENV_CACHE_RERANKED = "AI_KB_RETRIEVAL_CACHE_RERANKED";
    static final String ENV_L1_TTL = "AI_KB_RETRIEVAL_CACHE_L1_TTL_SECONDS";
    static final String ENV_L2_TTL = "AI_KB_RETRIEVAL_CACHE_L2_TTL_SECONDS";
    static final String ENV_KEY_PREFIX = "AI_KB_RETRIEVAL_CACHE_KEY_PREFIX";
    static final String ENV_MAX_RESULT_SIZE = "AI_KB_RETRIEVAL_CACHE_MAX_RESULT_SIZE";
    static final String ENV_LONG_QUERY = "AI_KB_RETRIEVAL_CACHE_LONG_QUERY_MAX_CHARS";
    static final String ENV_MQ_ENABLED = "AI_KB_RETRIEVAL_CACHE_MQ_ENABLED";

    static final String ENV_SOURCE_NAME = "kbRetrievalCacheEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "kbRetrievalCacheDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        putIfPresent(environment, overrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, overrides, L1_ENABLED, ENV_L1_ENABLED);
        putIfPresent(environment, overrides, L2_ENABLED, ENV_L2_ENABLED);
        putIfPresent(environment, overrides, CACHE_RERANKED, ENV_CACHE_RERANKED);
        putIfPresent(environment, overrides, L1_TTL, ENV_L1_TTL);
        putIfPresent(environment, overrides, L2_TTL, ENV_L2_TTL);
        putIfPresent(environment, overrides, KEY_PREFIX, ENV_KEY_PREFIX);
        putIfPresent(environment, overrides, MAX_RESULT_SIZE, ENV_MAX_RESULT_SIZE);
        putIfPresent(environment, overrides, LONG_QUERY_MAX_CHARS, ENV_LONG_QUERY);
        putIfPresent(environment, overrides, MQ_ENABLED, ENV_MQ_ENABLED);
        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, overrides));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.putIfAbsent(ENABLED, true);
        defaults.putIfAbsent(L1_ENABLED, true);
        defaults.putIfAbsent(L2_ENABLED, true);
        defaults.putIfAbsent(CACHE_RERANKED, true);
        defaults.putIfAbsent(L1_TTL, 30);
        defaults.putIfAbsent(L2_TTL, 300);
        defaults.putIfAbsent(KEY_PREFIX, "kb:retrieval:");
        defaults.putIfAbsent(MAX_RESULT_SIZE, 20);
        defaults.putIfAbsent(LONG_QUERY_MAX_CHARS, 200);
        defaults.putIfAbsent(MQ_ENABLED, true);
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE_NAME, defaults));
    }

    /**
     * 环境变量存在时写入覆盖值。
     *
     * @param env    Spring 环境
     * @param target 覆盖集合
     * @param key    配置键
     * @param envKey 环境变量名
     */
    private void putIfPresent(ConfigurableEnvironment env, Map<String, Object> target, String key, String envKey) {
        String value = env.getProperty(envKey);
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 34;
    }
}
