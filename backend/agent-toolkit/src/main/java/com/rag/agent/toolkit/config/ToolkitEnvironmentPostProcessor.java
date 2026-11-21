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
 * 工具中心环境后置处理器 ToolkitEnvironmentPostProcessor（P11）
 * ----------------------------------------------------------------------------
 * 与 P6 NacosMode / P7 MilvusMode 后置处理器同构：
 *   1. 显式环境变量 AI_AGENT_TOOLKIT_* 以 addFirst 强制覆盖（运维兜底）；
 *   2. 其余键以 addLast 提供默认值，绝不压住 Nacos / application.yml 的显式配置
 *      （门禁②要求 Nacos 下发 ai.agent.toolkit.enabled=false 能热生效）。
 *
 * order = HIGHEST_PRECEDENCE + 22：晚于 ConfigDataEnvironmentPostProcessor(+10)，
 * 保证 application.yml 已加载后再补默认值。
 * ============================================================================
 */
public class ToolkitEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 总开关。 */
    public static final String ENABLED = "ai.agent.toolkit.enabled";
    /** 扫描包。 */
    public static final String SCAN_PACKAGES = "ai.agent.toolkit.scan-packages";
    /** 默认限流阈值。 */
    public static final String DEFAULT_RPM = "ai.agent.toolkit.rate-limit.default-per-minute";
    /** 是否按用户分桶。 */
    public static final String PER_USER = "ai.agent.toolkit.rate-limit.per-user";
    /** 摘要最大字符数。 */
    public static final String LOG_MAX_CHARS = "ai.agent.toolkit.log.max-chars";
    /** 示例接口开关。 */
    public static final String DEMO_ENABLED = "ai.agent.toolkit.demo.enabled";
    /** 示例最大工具轮次。 */
    public static final String DEMO_MAX_INVOCATIONS = "ai.agent.toolkit.demo.max-tool-invocations";
    /** 示例记忆窗口。 */
    public static final String DEMO_MAX_MEMORY = "ai.agent.toolkit.demo.max-memory-messages";
    /** P12：分布式限流开关。 */
    public static final String DISTRIBUTED_ENABLED = "ai.agent.toolkit.rate-limit.distributed.enabled";
    /** P12：分布式限流 key 前缀。 */
    public static final String DISTRIBUTED_KEY_PREFIX = "ai.agent.toolkit.rate-limit.distributed.key-prefix";
    /** P12：审计入库开关。 */
    public static final String AUDIT_ENABLED = "ai.agent.toolkit.audit.enabled";
    /** P12：审计查询开关。 */
    public static final String AUDIT_QUERY_ENABLED = "ai.agent.toolkit.audit.query-enabled";

    static final String ENV_ENABLED = "AI_AGENT_TOOLKIT_ENABLED";
    static final String ENV_SCAN_PACKAGES = "AI_AGENT_TOOLKIT_SCAN_PACKAGES";
    static final String ENV_DEFAULT_RPM = "AI_AGENT_TOOLKIT_RPM";
    static final String ENV_PER_USER = "AI_AGENT_TOOLKIT_PER_USER";
    static final String ENV_DEMO_ENABLED = "AI_AGENT_TOOLKIT_DEMO_ENABLED";
    static final String ENV_DISTRIBUTED_ENABLED = "AI_AGENT_TOOLKIT_RATELIMIT_DISTRIBUTED_ENABLED";
    static final String ENV_DISTRIBUTED_KEY_PREFIX = "AI_AGENT_TOOLKIT_RATELIMIT_KEY_PREFIX";
    static final String ENV_AUDIT_ENABLED = "AI_AGENT_TOOLKIT_AUDIT_ENABLED";
    static final String ENV_AUDIT_QUERY_ENABLED = "AI_AGENT_TOOLKIT_AUDIT_QUERY_ENABLED";

    static final String ENV_SOURCE_NAME = "agentToolkitEnvOverrides";
    static final String DEFAULT_SOURCE_NAME = "agentToolkitDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> envOverrides = new LinkedHashMap<>();
        putIfPresent(environment, envOverrides, ENABLED, ENV_ENABLED);
        putIfPresent(environment, envOverrides, SCAN_PACKAGES, ENV_SCAN_PACKAGES);
        putIfPresent(environment, envOverrides, DEFAULT_RPM, ENV_DEFAULT_RPM);
        putIfPresent(environment, envOverrides, PER_USER, ENV_PER_USER);
        putIfPresent(environment, envOverrides, DEMO_ENABLED, ENV_DEMO_ENABLED);
        putIfPresent(environment, envOverrides, DISTRIBUTED_ENABLED, ENV_DISTRIBUTED_ENABLED);
        putIfPresent(environment, envOverrides, DISTRIBUTED_KEY_PREFIX, ENV_DISTRIBUTED_KEY_PREFIX);
        putIfPresent(environment, envOverrides, AUDIT_ENABLED, ENV_AUDIT_ENABLED);
        putIfPresent(environment, envOverrides, AUDIT_QUERY_ENABLED, ENV_AUDIT_QUERY_ENABLED);
        if (!envOverrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(ENV_SOURCE_NAME, envOverrides));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.putIfAbsent(ENABLED, "true");
        defaults.put(SCAN_PACKAGES, "com.rag");
        defaults.put(DEFAULT_RPM, "60");
        defaults.put(PER_USER, "true");
        defaults.put(LOG_MAX_CHARS, "120");
        defaults.put(DEMO_ENABLED, "true");
        defaults.put(DEMO_MAX_INVOCATIONS, "4");
        defaults.put(DEMO_MAX_MEMORY, "10");
        defaults.put(DISTRIBUTED_ENABLED, "true");
        defaults.put(DISTRIBUTED_KEY_PREFIX, "agent:tool:ratelimit");
        defaults.put(AUDIT_ENABLED, "true");
        defaults.put(AUDIT_QUERY_ENABLED, "true");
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

    /** 晚于 config-data（+10）与 P6/P7 后置处理器，仅补最低优先级默认值。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 22;
    }
}
