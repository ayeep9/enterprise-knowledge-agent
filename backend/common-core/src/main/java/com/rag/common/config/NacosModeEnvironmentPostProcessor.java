package com.rag.common.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * P6：Nacos 双模式开关（docker 容器 Nacos / 外部独立 Nacos）。
 *
 * <p>配置文件中的声明（各服务 application.yml 顶层）：</p>
 * <pre>
 * nacos:
 *   docker-mode: ${NACOS_DOCKER_MODE:true}   # true=项目容器 rag-nacos；false=外部独立 Nacos
 *   docker:
 *     addr: ${NACOS_DOCKER_ADDR:127.0.0.1:18848}
 *   external:
 *     addr: ${NACOS_EXTERNAL_ADDR:127.0.0.1:8848}
 * </pre>
 *
 * <p>实现说明：{@code spring.config.import: optional:nacos:xxx.yaml} 在 config-data 阶段解析，
 * 早于 application.yml 装配，因此本后置处理器在 ConfigDataEnvironmentPostProcessor 之前执行，
 * 直接读取系统属性 / 环境变量并把最终的 {@code spring.cloud.nacos.server-addr} 放到属性源首位。
 * YAML 中的同名字段用于声明与 actuator/env 回显；两者取值来源一致（环境变量优先）。
 * 优先级：NACOS_SERVER_ADDR（显式覆盖，兼容旧用法） &gt; 模式地址 &gt; 默认值。</p>
 */
public class NacosModeEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String MODE_PROPERTY = "nacos.docker-mode";
    public static final String DOCKER_ADDR_PROPERTY = "nacos.docker.addr";
    public static final String EXTERNAL_ADDR_PROPERTY = "nacos.external.addr";
    public static final String SERVER_ADDR_PROPERTY = "spring.cloud.nacos.server-addr";
    public static final String SENTINEL_ADDR_PROPERTY = "sentinel.nacos.server-addr";
    public static final String ACTIVE_ADDR_PROPERTY = "nacos.active.addr";

    public static final String DEFAULT_DOCKER_ADDR = "127.0.0.1:18848";
    public static final String DEFAULT_EXTERNAL_ADDR = "127.0.0.1:8848";

    static final String ENV_MODE = "NACOS_DOCKER_MODE";
    static final String ENV_DOCKER_ADDR = "NACOS_DOCKER_ADDR";
    static final String ENV_EXTERNAL_ADDR = "NACOS_EXTERNAL_ADDR";
    static final String ENV_SERVER_ADDR = "NACOS_SERVER_ADDR";

    static final String PROPERTY_SOURCE_NAME = "nacosModeProperties";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        boolean dockerMode = isDockerMode(environment);
        String address = resolveAddress(environment, dockerMode);

        Map<String, Object> resolved = new LinkedHashMap<>();
        resolved.put(SERVER_ADDR_PROPERTY, address);
        resolved.put(SENTINEL_ADDR_PROPERTY, address);
        resolved.put(MODE_PROPERTY, String.valueOf(dockerMode));
        resolved.put(ACTIVE_ADDR_PROPERTY, address);
        environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, resolved));

        System.out.println("[NacosMode] docker-mode=" + dockerMode
                + " (" + (dockerMode ? "项目容器 rag-nacos" : "外部独立 Nacos") + ")"
                + " server-addr=" + address);
    }

    /** true=容器 Nacos（默认）；false=外部独立 Nacos。 */
    public static boolean isDockerMode(ConfigurableEnvironment environment) {
        String raw = firstNonBlank(
                environment.getProperty(MODE_PROPERTY),
                environment.getProperty(ENV_MODE),
                "true");
        return Boolean.parseBoolean(raw.trim());
    }

    /** 显式 NACOS_SERVER_ADDR 优先，其次按模式取地址。 */
    public static String resolveAddress(ConfigurableEnvironment environment, boolean dockerMode) {
        String explicit = trimToNull(environment.getProperty(ENV_SERVER_ADDR));
        if (explicit != null) {
            return explicit;
        }
        String modeSpecific = dockerMode
                ? firstNonBlank(environment.getProperty(ENV_DOCKER_ADDR), environment.getProperty(DOCKER_ADDR_PROPERTY), DEFAULT_DOCKER_ADDR)
                : firstNonBlank(environment.getProperty(ENV_EXTERNAL_ADDR), environment.getProperty(EXTERNAL_ADDR_PROPERTY), DEFAULT_EXTERNAL_ADDR);
        return modeSpecific == null ? DEFAULT_DOCKER_ADDR : modeSpecific.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            String trimmed = trimToNull(value);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 先于 config-data 导入执行（ConfigDataEnvironmentPostProcessor = HIGHEST_PRECEDENCE + 10）。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 5;
    }
}
