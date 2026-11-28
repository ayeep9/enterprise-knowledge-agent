package com.rag.bridge.langchain4j.stream;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * P15 流式输出环境后置处理器（沿用 P6/P7/P10 的「显式覆盖 + 缺省兜底」双段做法）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 环境变量 AI_AGENT_STREAM_* 显式覆盖 → 属性源首位（容器/CI 可强制覆盖）；
 *   2. ai.agent.stream.* 缺省兜底 → 属性源末位（仅在 Nacos/yml 均未提供该键时生效）；
 *   3. 启动打印 [StreamMode] 摘要，便于门禁核验。
 *
 * 执行时机：晚于 ConfigDataEnvironmentPostProcessor（+10）与 BridgeEnvironmentPostProcessor（+20），
 * 保证 Nacos 配置已导入，兜底不会压住远端动态配置（门禁⑦热刷新）。
 * ============================================================================
 */
public class StreamEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String ENABLED_PROPERTY = "ai.agent.stream.enabled";
    public static final String CHUNK_SIZE_PROPERTY = "ai.agent.stream.chunk-size";
    public static final String MIN_INTERVAL_MS_PROPERTY = "ai.agent.stream.min-interval-ms";
    public static final String THROTTLE_ENABLED_PROPERTY = "ai.agent.stream.throttle-enabled";
    public static final String SSE_TIMEOUT_SECONDS_PROPERTY = "ai.agent.stream.sse-timeout-seconds";
    public static final String TOOL_EVENTS_ENABLED_PROPERTY = "ai.agent.stream.tool-events-enabled";

    /** P30：工具明细帧开关（tool_detail，默认关，避免前端流量膨胀）。 */
    public static final String TOOL_DETAIL_ENABLED_PROPERTY = "ai.agent.stream.tool-detail-enabled";

    /** P16：旧 /api/chat/stream 路由开关（false=返回降级提示）。 */
    public static final String LEGACY_ROUTE_ENABLED_PROPERTY = "ai.agent.stream.legacy-route.enabled";

    /** P16：调试面板总开关（false=接口 403）。 */
    public static final String DEBUG_ENABLED_PROPERTY = "ai.agent.stream.debug.enabled";

    /** P16：调试记录保留条数。 */
    public static final String DEBUG_MAX_ENTRIES_PROPERTY = "ai.agent.stream.debug.max-entries";

    /** P16：调试列表单次上限。 */
    public static final String DEBUG_LIST_LIMIT_PROPERTY = "ai.agent.stream.debug.list-limit";

    /** P16：压测并发提示值（脚本读取）。 */
    public static final String STRESS_MAX_CONCURRENCY_PROPERTY = "ai.agent.stream.stress.max-concurrency";

    static final String EXPLICIT_SOURCE = "streamModeExplicitProperties";
    static final String DEFAULT_SOURCE = "streamModeDefaultProperties";

    /** 环境变量 → 配置键（显式覆盖，addFirst）。 */
    private static final Map<String, String> ENV_MAPPING = new LinkedHashMap<>();

    /** 配置键 → 兜底默认值（addLast，只在键缺失时生效）。 */
    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();

    static {
        ENV_MAPPING.put("AI_AGENT_STREAM_ENABLED", ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_CHUNK_SIZE", CHUNK_SIZE_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_MIN_INTERVAL_MS", MIN_INTERVAL_MS_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_THROTTLE_ENABLED", THROTTLE_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_SSE_TIMEOUT_SECONDS", SSE_TIMEOUT_SECONDS_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_TOOL_EVENTS_ENABLED", TOOL_EVENTS_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_TOOL_DETAIL_ENABLED", TOOL_DETAIL_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_LEGACY_ROUTE_ENABLED", LEGACY_ROUTE_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_DEBUG_ENABLED", DEBUG_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_DEBUG_MAX_ENTRIES", DEBUG_MAX_ENTRIES_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_DEBUG_LIST_LIMIT", DEBUG_LIST_LIMIT_PROPERTY);
        ENV_MAPPING.put("AI_AGENT_STREAM_STRESS_MAX_CONCURRENCY", STRESS_MAX_CONCURRENCY_PROPERTY);

        DEFAULTS.put(ENABLED_PROPERTY, "true");
        DEFAULTS.put(CHUNK_SIZE_PROPERTY, "24");
        DEFAULTS.put(MIN_INTERVAL_MS_PROPERTY, "40");
        DEFAULTS.put(THROTTLE_ENABLED_PROPERTY, "true");
        DEFAULTS.put(SSE_TIMEOUT_SECONDS_PROPERTY, "120");
        DEFAULTS.put(TOOL_EVENTS_ENABLED_PROPERTY, "true");
        DEFAULTS.put(TOOL_DETAIL_ENABLED_PROPERTY, "false");
        DEFAULTS.put(LEGACY_ROUTE_ENABLED_PROPERTY, "true");
        DEFAULTS.put(DEBUG_ENABLED_PROPERTY, "true");
        DEFAULTS.put(DEBUG_MAX_ENTRIES_PROPERTY, "200");
        DEFAULTS.put(DEBUG_LIST_LIMIT_PROPERTY, "50");
        DEFAULTS.put(STRESS_MAX_CONCURRENCY_PROPERTY, "8");
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> explicit = new LinkedHashMap<>();
        ENV_MAPPING.forEach((envKey, property) -> {
            String value = trimToNull(environment.getProperty(envKey));
            if (value != null) {
                explicit.put(property, value);
            }
        });
        if (!explicit.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(EXPLICIT_SOURCE, explicit));
        }

        Map<String, Object> defaults = new LinkedHashMap<>();
        DEFAULTS.forEach((property, value) -> {
            if (trimToNull(environment.getProperty(property)) == null) {
                defaults.put(property, value);
            }
        });
        if (!defaults.isEmpty()) {
            environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_SOURCE, defaults));
        }

        System.out.println("[StreamMode] enabled=" + environment.getProperty(ENABLED_PROPERTY)
                + " chunkSize=" + environment.getProperty(CHUNK_SIZE_PROPERTY)
                + " minIntervalMs=" + environment.getProperty(MIN_INTERVAL_MS_PROPERTY)
                + " throttle=" + environment.getProperty(THROTTLE_ENABLED_PROPERTY)
                + " sseTimeoutSeconds=" + environment.getProperty(SSE_TIMEOUT_SECONDS_PROPERTY)
                + " toolEvents=" + environment.getProperty(TOOL_EVENTS_ENABLED_PROPERTY)
                + " toolDetail=" + environment.getProperty(TOOL_DETAIL_ENABLED_PROPERTY)
                + (explicit.isEmpty() ? "" : " (显式环境变量覆盖 " + explicit.keySet() + ")"));
        System.out.println("[StreamRouteMode] legacyRoute=" + environment.getProperty(LEGACY_ROUTE_ENABLED_PROPERTY)
                + " debug=" + environment.getProperty(DEBUG_ENABLED_PROPERTY)
                + " maxEntries=" + environment.getProperty(DEBUG_MAX_ENTRIES_PROPERTY)
                + " listLimit=" + environment.getProperty(DEBUG_LIST_LIMIT_PROPERTY)
                + " stressMaxConcurrency=" + environment.getProperty(STRESS_MAX_CONCURRENCY_PROPERTY));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 晚于 BridgeEnvironmentPostProcessor(+20)，确保桥接配置已就绪。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 26;
    }
}