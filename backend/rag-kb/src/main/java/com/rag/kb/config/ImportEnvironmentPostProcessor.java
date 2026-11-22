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
 * 导入环境后置处理器 ImportEnvironmentPostProcessor（P17）
 * ----------------------------------------------------------------------------
 * 与 P7 MilvusMode / P11 Toolkit 同构：
 *   1. 显式环境变量 AI_KB_IMPORT_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 其余键以 addLast 补默认值，绝不压住 Nacos / application.yml 的显式配置
 *      （门禁⑤要求 Nacos 下发 ai.kb.import.* 免重启生效）。
 *
 * order = HIGHEST_PRECEDENCE + 28：晚于 ConfigDataEnvironmentPostProcessor(+10)
 * 与 P11/P13/P15 各处理器，保证 yml 已加载后再兜底。
 * ============================================================================
 */
public class ImportEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 总开关。 */
    public static final String ENABLED = "ai.kb.import.enabled";
    /** MQ 开关。 */
    public static final String MQ_ENABLED = "ai.kb.import.mq-enabled";
    /** 白名单。 */
    public static final String ALLOWED_EXTENSIONS = "ai.kb.import.allowed-extensions";
    /** 单文件上限。 */
    public static final String MAX_FILE_SIZE = "ai.kb.import.max-file-size-bytes";
    /** 批量上限。 */
    public static final String MAX_BATCH = "ai.kb.import.max-batch-count";
    /** 并发阈值。 */
    public static final String MAX_CONCURRENT = "ai.kb.import.max-concurrent-tasks";
    /** 最大尝试次数。 */
    public static final String MAX_RETRY = "ai.kb.import.max-retry";
    /** 首次退避。 */
    public static final String RETRY_BACKOFF = "ai.kb.import.retry-backoff-ms";
    /** 死信开关。 */
    public static final String DEAD_LETTER_ENABLED = "ai.kb.import.dead-letter-enabled";

    static final String ENV_ENABLED = "AI_KB_IMPORT_ENABLED";
    static final String ENV_MQ_ENABLED = "AI_KB_IMPORT_MQ_ENABLED";
    static final String ENV_ALLOWED = "AI_KB_IMPORT_ALLOWED_EXTENSIONS";
    static final String ENV_MAX_FILE_SIZE = "AI_KB_IMPORT_MAX_FILE_SIZE_BYTES";
    static final String ENV_MAX_BATCH = "AI_KB_IMPORT_MAX_BATCH";
    static final String ENV_MAX_CONCURRENT = "AI_KB_IMPORT_MAX_CONCURRENT";
    static final String ENV_MAX_RETRY = "AI_KB_IMPORT_MAX_RETRY";
    static final String ENV_RETRY_BACKOFF = "AI_KB_IMPORT_RETRY_BACKOFF_MS";
    static final String ENV_DEAD_LETTER = "AI_KB_IMPORT_DEAD_LETTER_ENABLED";

    static final String ENV_SOURCE_NAME = "kbImportEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "kbImportDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> envOverrides = new LinkedHashMap<>();
        putIfPresent(environment, envOverrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, envOverrides, MQ_ENABLED, ENV_MQ_ENABLED);
        putIfPresent(environment, envOverrides, ALLOWED_EXTENSIONS, ENV_ALLOWED);
        putIfPresent(environment, envOverrides, MAX_FILE_SIZE, ENV_MAX_FILE_SIZE);
        putIfPresent(environment, envOverrides, MAX_BATCH, ENV_MAX_BATCH);
        putIfPresent(environment, envOverrides, MAX_CONCURRENT, ENV_MAX_CONCURRENT);
        putIfPresent(environment, envOverrides, MAX_RETRY, ENV_MAX_RETRY);
        putIfPresent(environment, envOverrides, RETRY_BACKOFF, ENV_RETRY_BACKOFF);
        putIfPresent(environment, envOverrides, DEAD_LETTER_ENABLED, ENV_DEAD_LETTER);
        if (!envOverrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, envOverrides));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        putIfAbsent(defaults, ENABLED, true);
        putIfAbsent(defaults, MQ_ENABLED, true);
        putIfAbsent(defaults, ALLOWED_EXTENSIONS, "pdf,md,docx,txt");
        putIfAbsent(defaults, MAX_FILE_SIZE, 52428800L);
        putIfAbsent(defaults, MAX_BATCH, 10);
        putIfAbsent(defaults, MAX_CONCURRENT, 4);
        putIfAbsent(defaults, MAX_RETRY, 3);
        putIfAbsent(defaults, RETRY_BACKOFF, 3000L);
        putIfAbsent(defaults, DEAD_LETTER_ENABLED, true);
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
        return Ordered.HIGHEST_PRECEDENCE + 28;
    }
}
