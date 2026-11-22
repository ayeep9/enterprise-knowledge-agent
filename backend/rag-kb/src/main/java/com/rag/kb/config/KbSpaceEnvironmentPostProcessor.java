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
 * 空间配置环境后置处理器 KbSpaceEnvironmentPostProcessor（P19）
 * ----------------------------------------------------------------------------
 * 与 P7/P11/P13/P17/P18 同构：
 *   1. 显式环境变量 AI_KB_SPACE_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 其余键以 addLast 补默认值，绝不压住 Nacos / application.yml 的显式配置，
 *      保证门禁⑤「Nacos 指定 spaceId 禁用免重启生效」。
 *
 * order = HIGHEST_PRECEDENCE + 32：晚于 ConfigDataEnvironmentPostProcessor(+10)
 * 与 P18 RecycleEnvironmentPostProcessor(+30)。
 * ============================================================================
 */
public class KbSpaceEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 总开关。 */
    public static final String ENABLED = "ai.kb.space.enabled";
    /** RBAC 开关。 */
    public static final String RBAC_ENABLED = "ai.kb.space.rbac-enabled";
    /** 配额开关。 */
    public static final String QUOTA_ENABLED = "ai.kb.space.quota-enabled";
    /** 审计开关。 */
    public static final String AUDIT_ENABLED = "ai.kb.space.audit-enabled";
    /** 默认文档上限。 */
    public static final String DEFAULT_MAX_DOCUMENTS = "ai.kb.space.default-max-documents";
    /** 默认分片上限。 */
    public static final String DEFAULT_MAX_CHUNKS = "ai.kb.space.default-max-chunks";
    /** 默认存储上限。 */
    public static final String DEFAULT_MAX_STORAGE = "ai.kb.space.default-max-storage-bytes";
    /** 超限排队放行。 */
    public static final String ALLOW_QUEUE = "ai.kb.space.allow-queue-when-exceeded";
    /** 停用空间检索放行。 */
    public static final String READ_ALLOWED_WHEN_DISABLED = "ai.kb.space.read-allowed-when-disabled";
    /** 平台管理员旁路。 */
    public static final String ALLOW_PLATFORM_ADMIN = "ai.kb.space.allow-platform-admin";

    static final String ENV_ENABLED = "AI_KB_SPACE_ENABLED";
    static final String ENV_RBAC_ENABLED = "AI_KB_SPACE_RBAC_ENABLED";
    static final String ENV_QUOTA_ENABLED = "AI_KB_SPACE_QUOTA_ENABLED";
    static final String ENV_AUDIT_ENABLED = "AI_KB_SPACE_AUDIT_ENABLED";
    static final String ENV_MAX_DOCUMENTS = "AI_KB_SPACE_DEFAULT_MAX_DOCUMENTS";
    static final String ENV_MAX_CHUNKS = "AI_KB_SPACE_DEFAULT_MAX_CHUNKS";
    static final String ENV_MAX_STORAGE = "AI_KB_SPACE_DEFAULT_MAX_STORAGE_BYTES";
    static final String ENV_ALLOW_QUEUE = "AI_KB_SPACE_ALLOW_QUEUE_WHEN_EXCEEDED";
    static final String ENV_READ_ALLOWED = "AI_KB_SPACE_READ_ALLOWED_WHEN_DISABLED";
    static final String ENV_PLATFORM_ADMIN = "AI_KB_SPACE_ALLOW_PLATFORM_ADMIN";

    static final String ENV_SOURCE_NAME = "kbSpaceEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "kbSpaceDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        putIfPresent(environment, overrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, overrides, RBAC_ENABLED, ENV_RBAC_ENABLED);
        putIfPresent(environment, overrides, QUOTA_ENABLED, ENV_QUOTA_ENABLED);
        putIfPresent(environment, overrides, AUDIT_ENABLED, ENV_AUDIT_ENABLED);
        putIfPresent(environment, overrides, DEFAULT_MAX_DOCUMENTS, ENV_MAX_DOCUMENTS);
        putIfPresent(environment, overrides, DEFAULT_MAX_CHUNKS, ENV_MAX_CHUNKS);
        putIfPresent(environment, overrides, DEFAULT_MAX_STORAGE, ENV_MAX_STORAGE);
        putIfPresent(environment, overrides, ALLOW_QUEUE, ENV_ALLOW_QUEUE);
        putIfPresent(environment, overrides, READ_ALLOWED_WHEN_DISABLED, ENV_READ_ALLOWED);
        putIfPresent(environment, overrides, ALLOW_PLATFORM_ADMIN, ENV_PLATFORM_ADMIN);
        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, overrides));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.putIfAbsent(ENABLED, true);
        defaults.putIfAbsent(RBAC_ENABLED, true);
        defaults.putIfAbsent(QUOTA_ENABLED, true);
        defaults.putIfAbsent(AUDIT_ENABLED, true);
        defaults.putIfAbsent(DEFAULT_MAX_DOCUMENTS, 1000);
        defaults.putIfAbsent(DEFAULT_MAX_CHUNKS, 100000);
        defaults.putIfAbsent(DEFAULT_MAX_STORAGE, 1073741824L);
        defaults.putIfAbsent(ALLOW_QUEUE, false);
        defaults.putIfAbsent(READ_ALLOWED_WHEN_DISABLED, true);
        defaults.putIfAbsent(ALLOW_PLATFORM_ADMIN, true);
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE_NAME, defaults));
    }

    /** 环境变量存在时写入覆盖值。 */
    private void putIfPresent(ConfigurableEnvironment env, Map<String, Object> target, String key, String envKey) {
        String value = env.getProperty(envKey);
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 32;
    }
}
