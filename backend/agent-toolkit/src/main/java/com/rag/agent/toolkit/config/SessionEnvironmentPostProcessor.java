package com.rag.agent.toolkit.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 会话配置环境后置处理器 SessionEnvironmentPostProcessor（P13）
 * ----------------------------------------------------------------------------
 * 与 P6 NacosMode / P7 MilvusMode / P11 Toolkit 同构：
 *   1. 显式环境变量 AI_AGENT_TOOLKIT_SESSION_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 其余键以 addLast 提供默认值，绝不压住 Nacos / application.yml 显式配置
 *      （门禁②要求 Nacos 下发 TTL / 压缩阈值能热生效）。
 *
 * order = HIGHEST_PRECEDENCE + 24：晚于 ConfigDataEnvironmentPostProcessor(+10)
 * 与 P11 Toolkit(+22)，保证 application.yml 加载后只补最低优先级默认值。
 * ============================================================================
 */
public class SessionEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 持久化总开关。 */
    public static final String ENABLED = "ai.agent.toolkit.session.enabled";
    /** 自动压缩开关。 */
    public static final String AUTO_COMPRESS = "ai.agent.toolkit.session.auto-compress";
    /** TTL 秒。 */
    public static final String TTL_SECONDS = "ai.agent.toolkit.session.ttl-seconds";
    /** 最大消息条数。 */
    public static final String MAX_MESSAGE_COUNT = "ai.agent.toolkit.session.max-message-count";
    /** 压缩阈值。 */
    public static final String COMPRESS_THRESHOLD = "ai.agent.toolkit.session.compress-threshold";
    /** 压缩保留条数。 */
    public static final String KEEP_RECENT = "ai.agent.toolkit.session.keep-recent-messages";
    /** 摘要最大字符数。 */
    public static final String SUMMARY_MAX_CHARS = "ai.agent.toolkit.session.summary-max-chars";
    /** 压缩调用超时（毫秒）。 */
    public static final String COMPRESS_TIMEOUT_MS = "ai.agent.toolkit.session.compress-timeout-ms";
    /** TTL 清理任务开关。 */
    public static final String CLEANUP_ENABLED = "ai.agent.toolkit.session.cleanup-enabled";
    /** 异步写入开关。 */
    public static final String ASYNC_WRITE = "ai.agent.toolkit.session.async-write";

    static final String ENV_ENABLED = "AI_AGENT_TOOLKIT_SESSION_ENABLED";
    static final String ENV_AUTO_COMPRESS = "AI_AGENT_TOOLKIT_SESSION_AUTO_COMPRESS";
    static final String ENV_TTL_SECONDS = "AI_AGENT_TOOLKIT_SESSION_TTL_SECONDS";
    static final String ENV_MAX_MESSAGE_COUNT = "AI_AGENT_TOOLKIT_SESSION_MAX_MESSAGE_COUNT";
    static final String ENV_COMPRESS_THRESHOLD = "AI_AGENT_TOOLKIT_SESSION_COMPRESS_THRESHOLD";
    static final String ENV_KEEP_RECENT = "AI_AGENT_TOOLKIT_SESSION_KEEP_RECENT";
    static final String ENV_SUMMARY_MAX_CHARS = "AI_AGENT_TOOLKIT_SESSION_SUMMARY_MAX_CHARS";
    static final String ENV_COMPRESS_TIMEOUT_MS = "AI_AGENT_TOOLKIT_SESSION_COMPRESS_TIMEOUT_MS";
    static final String ENV_CLEANUP_ENABLED = "AI_AGENT_TOOLKIT_SESSION_CLEANUP_ENABLED";
    static final String ENV_ASYNC_WRITE = "AI_AGENT_TOOLKIT_SESSION_ASYNC_WRITE";

    static final String ENV_SOURCE_NAME = "agentSessionEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "agentSessionDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> envOverrides = new LinkedHashMap<>();
        putIfPresent(environment, envOverrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, envOverrides, AUTO_COMPRESS, ENV_AUTO_COMPRESS);
        putIfPresent(environment, envOverrides, TTL_SECONDS, ENV_TTL_SECONDS);
        putIfPresent(environment, envOverrides, MAX_MESSAGE_COUNT, ENV_MAX_MESSAGE_COUNT);
        putIfPresent(environment, envOverrides, COMPRESS_THRESHOLD, ENV_COMPRESS_THRESHOLD);
        putIfPresent(environment, envOverrides, KEEP_RECENT, ENV_KEEP_RECENT);
        putIfPresent(environment, envOverrides, SUMMARY_MAX_CHARS, ENV_SUMMARY_MAX_CHARS);
        putIfPresent(environment, envOverrides, COMPRESS_TIMEOUT_MS, ENV_COMPRESS_TIMEOUT_MS);
        putIfPresent(environment, envOverrides, CLEANUP_ENABLED, ENV_CLEANUP_ENABLED);
        putIfPresent(environment, envOverrides, ASYNC_WRITE, ENV_ASYNC_WRITE);
        if (!envOverrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, envOverrides));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put(ENABLED, "true");
        defaults.put(AUTO_COMPRESS, "true");
        defaults.put(TTL_SECONDS, "604800");
        defaults.put(MAX_MESSAGE_COUNT, "50");
        defaults.put(COMPRESS_THRESHOLD, "3000");
        defaults.put(KEEP_RECENT, "6");
        defaults.put(SUMMARY_MAX_CHARS, "800");
        defaults.put(COMPRESS_TIMEOUT_MS, "8000");
        defaults.put(CLEANUP_ENABLED, "true");
        defaults.put(ASYNC_WRITE, "true");
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE_NAME, defaults));
    }

    /**
     * 环境变量存在且非空时写入覆盖项。
     *
     * @param environment Spring 环境
     * @param target      覆盖 Map
     * @param property    属性名
     * @param envVar      环境变量名
     */
    private void putIfPresent(ConfigurableEnvironment environment, Map<String, Object> target,
                              String property, String envVar) {
        String value = environment.getProperty(envVar);
        if (value != null && !value.isBlank()) {
            target.put(property, value.trim());
        }
    }

    /** 晚于 config-data 与 P11 Toolkit，仅补最低优先级默认值。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 24;
    }
}