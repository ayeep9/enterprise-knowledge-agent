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
 * 回收站环境后置处理器 RecycleEnvironmentPostProcessor（P18）
 * ----------------------------------------------------------------------------
 * 与 P7/P11/P13/P17 同构：
 *   1. 显式环境变量 AI_KB_RECYCLE_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 其余键以 addLast 补默认值，绝不压住 Nacos / application.yml 的显式配置
 *      （门禁⑥要求 Nacos 下发 ai.kb.recycle.* 免重启生效）。
 *
 * order = HIGHEST_PRECEDENCE + 30：晚于 ConfigDataEnvironmentPostProcessor(+10)
 * 与 P17 ImportEnvironmentPostProcessor(+28)，保证 yml 已加载后再兜底。
 * ============================================================================
 */
public class RecycleEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 总开关。 */
    public static final String ENABLED = "ai.kb.recycle.enabled";
    /** 快照开关。 */
    public static final String SNAPSHOT_ENABLED = "ai.kb.recycle.snapshot-enabled";
    /** 回收站 TTL（秒）。 */
    public static final String TTL_SECONDS = "ai.kb.recycle.ttl-seconds";
    /** 定时清理开关。 */
    public static final String CLEAN_ENABLED = "ai.kb.recycle.clean-enabled";
    /** 定时清理间隔。 */
    public static final String CLEAN_FIXED_DELAY = "ai.kb.recycle.clean-fixed-delay-ms";
    /** 单批上限。 */
    public static final String MAX_BATCH = "ai.kb.recycle.max-batch";
    /** 快照上限。 */
    public static final String MAX_SNAPSHOTS = "ai.kb.recycle.max-snapshots";

    static final String ENV_ENABLED = "AI_KB_RECYCLE_ENABLED";
    static final String ENV_SNAPSHOT_ENABLED = "AI_KB_RECYCLE_SNAPSHOT_ENABLED";
    static final String ENV_TTL_SECONDS = "AI_KB_RECYCLE_TTL_SECONDS";
    static final String ENV_CLEAN_ENABLED = "AI_KB_RECYCLE_CLEAN_ENABLED";
    static final String ENV_CLEAN_FIXED_DELAY = "AI_KB_RECYCLE_CLEAN_FIXED_DELAY_MS";
    static final String ENV_MAX_BATCH = "AI_KB_RECYCLE_MAX_BATCH";
    static final String ENV_MAX_SNAPSHOTS = "AI_KB_RECYCLE_MAX_SNAPSHOTS";

    static final String ENV_SOURCE_NAME = "kbRecycleEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "kbRecycleDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> envOverrides = new LinkedHashMap<>();
        putIfPresent(environment, envOverrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, envOverrides, SNAPSHOT_ENABLED, ENV_SNAPSHOT_ENABLED);
        putIfPresent(environment, envOverrides, TTL_SECONDS, ENV_TTL_SECONDS);
        putIfPresent(environment, envOverrides, CLEAN_ENABLED, ENV_CLEAN_ENABLED);
        putIfPresent(environment, envOverrides, CLEAN_FIXED_DELAY, ENV_CLEAN_FIXED_DELAY);
        putIfPresent(environment, envOverrides, MAX_BATCH, ENV_MAX_BATCH);
        putIfPresent(environment, envOverrides, MAX_SNAPSHOTS, ENV_MAX_SNAPSHOTS);
        if (!envOverrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, envOverrides));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        putIfAbsent(defaults, ENABLED, true);
        putIfAbsent(defaults, SNAPSHOT_ENABLED, true);
        putIfAbsent(defaults, TTL_SECONDS, 604800L);
        putIfAbsent(defaults, CLEAN_ENABLED, true);
        putIfAbsent(defaults, CLEAN_FIXED_DELAY, 60000L);
        putIfAbsent(defaults, MAX_BATCH, 50);
        putIfAbsent(defaults, MAX_SNAPSHOTS, 5);
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE_NAME, defaults));
    }

    /** 环境变量存在时写入覆盖值。 */
    private void putIfPresent(ConfigurableEnvironment env, Map<String, Object> target, String key, String envKey) {
        String value = env.getProperty(envKey);
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    /** 仅当目标键缺失时补默认值（不覆盖 yml/Nacos）。 */
    private void putIfAbsent(Map<String, Object> target, String key, Object value) {
        target.putIfAbsent(key, value);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 30;
    }
}
