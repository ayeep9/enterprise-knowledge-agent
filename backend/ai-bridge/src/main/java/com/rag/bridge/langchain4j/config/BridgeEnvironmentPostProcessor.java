package com.rag.bridge.langchain4j.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * P10 桥接层环境后置处理器（跟随 P6/P7 的 Nacos 双模式做法）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 环境变量 AI_BRIDGE_* 显式覆盖 → 放入属性源首位（最高优先级，便于容器/CI 覆盖）；
 *   2. 缺省兜底值 → 放入属性源末位（最低优先级），保证 application.yml / Nacos 远端配置优先；
 *   3. 启动即打印生效参数，便于门禁核验「Nacos 改参免重启」。
 *
 * 执行时机：ConfigDataEnvironmentPostProcessor（HIGHEST_PRECEDENCE + 10）之后，
 * 因此 application.yml 与 {@code optional:nacos:xxx.yaml} 都已导入，兜底只补真正缺失的键。
 * ============================================================================
 */
public class BridgeEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String ENABLED_PROPERTY = "ai.bridge.enabled";
    public static final String MODEL_NAME_PROPERTY = "ai.bridge.model.name";
    public static final String MODEL_BASE_URL_PROPERTY = "ai.bridge.model.base-url";
    public static final String MODEL_API_KEY_PROPERTY = "ai.bridge.model.api-key";
    public static final String MODEL_TEMPERATURE_PROPERTY = "ai.bridge.model.temperature";
    public static final String MODEL_TOP_P_PROPERTY = "ai.bridge.model.top-p";
    public static final String MODEL_MAX_TOKENS_PROPERTY = "ai.bridge.model.max-tokens";
    public static final String MODEL_CONTEXT_WINDOW_PROPERTY = "ai.bridge.model.context-window";
    public static final String FALLBACK_ENABLED_PROPERTY = "ai.bridge.fallback.enabled";
    public static final String FALLBACK_THRESHOLD_PROPERTY = "ai.bridge.fallback.failure-threshold";
    public static final String FALLBACK_COOLDOWN_PROPERTY = "ai.bridge.fallback.cooldown-seconds";
    public static final String EXCEPTION_PASSTHROUGH_PROPERTY = "ai.bridge.exception.passthrough";
    public static final String DEMO_ENABLED_PROPERTY = "ai.bridge.demo.enabled";
    public static final String URL_COMPAT_ENABLED_PROPERTY = "ai.bridge.url-compat.enabled";
    public static final String PROBE_ENABLED_PROPERTY = "ai.bridge.probe.enabled";
    public static final String PROBE_TIMEOUT_MS_PROPERTY = "ai.bridge.probe.timeout-ms";

    static final String EXPLICIT_SOURCE = "bridgeModeExplicitProperties";
    static final String DEFAULT_SOURCE = "bridgeModeDefaultProperties";

    /** 环境变量 → 配置键（显式覆盖，addFirst）。 */
    private static final Map<String, String> ENV_MAPPING = new LinkedHashMap<>();

    /** 配置键 → 兜底默认值（addLast，只在键缺失时生效）。 */
    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();

    static {
        ENV_MAPPING.put("AI_BRIDGE_ENABLED", ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_MODEL", MODEL_NAME_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_BASE_URL", MODEL_BASE_URL_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_API_KEY", MODEL_API_KEY_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_TEMPERATURE", MODEL_TEMPERATURE_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_TOP_P", MODEL_TOP_P_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_MAX_TOKENS", MODEL_MAX_TOKENS_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_CONTEXT_WINDOW", MODEL_CONTEXT_WINDOW_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_FALLBACK_ENABLED", FALLBACK_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_PASSTHROUGH", EXCEPTION_PASSTHROUGH_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_URL_COMPAT_ENABLED", URL_COMPAT_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_PROBE_ENABLED", PROBE_ENABLED_PROPERTY);
        ENV_MAPPING.put("AI_BRIDGE_PROBE_TIMEOUT_MS", PROBE_TIMEOUT_MS_PROPERTY);

        DEFAULTS.put(ENABLED_PROPERTY, "true");
        DEFAULTS.put(MODEL_NAME_PROPERTY, "qwen3-4b:latest");
        DEFAULTS.put(MODEL_BASE_URL_PROPERTY, "http://127.0.0.1:11434/v1");
        DEFAULTS.put(MODEL_API_KEY_PROPERTY, "ollama");
        DEFAULTS.put(MODEL_TEMPERATURE_PROPERTY, "0.2");
        DEFAULTS.put(MODEL_TOP_P_PROPERTY, "0.9");
        DEFAULTS.put(MODEL_MAX_TOKENS_PROPERTY, "512");
        DEFAULTS.put(MODEL_CONTEXT_WINDOW_PROPERTY, "4096");
        DEFAULTS.put(FALLBACK_ENABLED_PROPERTY, "true");
        DEFAULTS.put(FALLBACK_THRESHOLD_PROPERTY, "3");
        DEFAULTS.put(FALLBACK_COOLDOWN_PROPERTY, "30");
        DEFAULTS.put(EXCEPTION_PASSTHROUGH_PROPERTY, "true");
        DEFAULTS.put(DEMO_ENABLED_PROPERTY, "true");
        DEFAULTS.put(URL_COMPAT_ENABLED_PROPERTY, "true");
        DEFAULTS.put(PROBE_ENABLED_PROPERTY, "true");
        DEFAULTS.put(PROBE_TIMEOUT_MS_PROPERTY, "3000");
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

        // EnvironmentPostProcessor 阶段日志系统尚未就绪，沿用 P6/P7 的 System.out 约定
        System.out.println("[BridgeMode] " + describe(environment, explicit));
    }

    /** 汇总当前生效参数（显式覆盖已写入属性源，直接读 environment 即为最终值）。 */
    private String describe(ConfigurableEnvironment environment, Map<String, Object> explicit) {
        return "enabled=" + environment.getProperty(ENABLED_PROPERTY)
                + " model=" + environment.getProperty(MODEL_NAME_PROPERTY)
                + " baseUrl=" + environment.getProperty(MODEL_BASE_URL_PROPERTY)
                + " temperature=" + environment.getProperty(MODEL_TEMPERATURE_PROPERTY)
                + " topP=" + environment.getProperty(MODEL_TOP_P_PROPERTY)
                + " maxTokens=" + environment.getProperty(MODEL_MAX_TOKENS_PROPERTY)
                + " contextWindow=" + environment.getProperty(MODEL_CONTEXT_WINDOW_PROPERTY)
                + " fallback=" + environment.getProperty(FALLBACK_ENABLED_PROPERTY)
                + " passthrough=" + environment.getProperty(EXCEPTION_PASSTHROUGH_PROPERTY)
                + " urlCompat=" + environment.getProperty(URL_COMPAT_ENABLED_PROPERTY)
                + " probe=" + environment.getProperty(PROBE_ENABLED_PROPERTY)
                + "(" + environment.getProperty(PROBE_TIMEOUT_MS_PROPERTY) + "ms)"
                + (explicit.isEmpty() ? "" : " (显式环境变量覆盖 " + explicit.keySet() + ")");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 晚于 ConfigDataEnvironmentPostProcessor（+10），确保 yml/Nacos 已导入后再兜底。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
