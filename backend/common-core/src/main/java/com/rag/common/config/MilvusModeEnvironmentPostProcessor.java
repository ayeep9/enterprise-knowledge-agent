package com.rag.common.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * P7：Milvus 双模式开关（项目容器 rag-milvus / 原本地 Milvus 实例）。
 *
 * <p>配置文件中的声明（各服务 application.yml 顶层）：</p>
 * <pre>
 * milvus:
 *   docker-mode: ${MILVUS_DOCKER_MODE:true}      # true=项目容器 rag-milvus；false=原本地 Milvus
 *   docker:
 *     uri: ${MILVUS_DOCKER_URI:http://127.0.0.1:19531}
 *   external:
 *     uri: ${MILVUS_EXTERNAL_URI:http://127.0.0.1:19530}
 * </pre>
 *
 * <p>与 P6 NacosModeEnvironmentPostProcessor 同构，但优先级编排相反：必须让
 * <b>Nacos / application.yml 中显式配置的 {@code rag.milvus.uri} 优先</b>（门禁③要求
 * Nacos 动态下发可热切换），模式地址只作<b>兜底默认值</b>。因此本处理器 order 设为
 * {@code HIGHEST_PRECEDENCE + 20}（晚于 config-data 的 +10），把 {@code rag.milvus.uri}
 * 以 {@code addLast} 追加为最低优先级默认值：</p>
 * <pre>
 * 优先级：MILVUS_URI（运维显式强制，addFirst） &gt; Nacos / application.yml / application-docker.yml
 *         &gt; 模式默认值（docker 19531 / external 19530）
 * </pre>
 * <p>业务代码（MilvusVectorStore / MilvusCollectionManager / HealthController）零改动；
 * 地址缺少 scheme 时自动补 {@code http://}。</p>
 *
 * <p>切换模式不改库、不迁数据：两种模式都连同一个 collection（默认 rag_chunks），
 * 存量向量按目标实例自身数据为准；本项目容器模式下数据在命名卷 rag-milvus-data。</p>
 */
public class MilvusModeEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** true=项目容器 Milvus（默认）；false=原本地 Milvus 实例。 */
    public static final String MODE_PROPERTY = "milvus.docker-mode";
    /** 容器模式地址声明位（仅用于回显 / 覆盖来源）。 */
    public static final String DOCKER_URI_PROPERTY = "milvus.docker.uri";
    /** 外部（本地）模式地址声明位。 */
    public static final String EXTERNAL_URI_PROPERTY = "milvus.external.uri";
    /** 业务实际读取的地址（rag.milvus.uri），由本处理器覆盖。 */
    public static final String TARGET_URI_PROPERTY = "rag.milvus.uri";
    /** 当前生效地址（只读回显，便于 actuator/env 排查）。 */
    public static final String ACTIVE_URI_PROPERTY = "milvus.active.uri";

    /** 容器模式：宿主进程连容器（19531->19530）；容器内进程用 MILVUS_DOCKER_URI=http://rag-milvus:19530。 */
    public static final String DEFAULT_DOCKER_URI = "http://127.0.0.1:19531";
    /** 本地模式：D 盘本地部署的 Milvus 默认 gRPC 端口。 */
    public static final String DEFAULT_EXTERNAL_URI = "http://127.0.0.1:19530";

    static final String ENV_MODE = "MILVUS_DOCKER_MODE";
    static final String ENV_DOCKER_URI = "MILVUS_DOCKER_URI";
    static final String ENV_EXTERNAL_URI = "MILVUS_EXTERNAL_URI";
    static final String ENV_URI = "MILVUS_URI";

    static final String PROPERTY_SOURCE_NAME = "milvusModeProperties";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        boolean dockerMode = isDockerMode(environment);
        String modeUri = modeDefaultUri(environment, dockerMode);
        String explicit = trimToNull(environment.getProperty(ENV_URI));

        Map<String, Object> resolved = new LinkedHashMap<>();
        // 显式 MILVUS_URI：运维强制覆盖，置首位
        if (explicit != null) {
            resolved.put(TARGET_URI_PROPERTY, normalize(explicit));
        }
        // 只读回显：当前生效地址
        resolved.put(ACTIVE_URI_PROPERTY, resolveUri(environment, dockerMode));
        resolved.put(MODE_PROPERTY, String.valueOf(dockerMode));

        if (explicit != null) {
            environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, resolved));
        } else {
            // 兜底默认值：仅当 Nacos / yml 未显式配置 rag.milvus.uri 时生效（addLast 最低优先级）
            if (trimToNull(environment.getProperty(TARGET_URI_PROPERTY)) == null) {
                resolved.put(TARGET_URI_PROPERTY, modeUri);
            }
            environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, resolved));
        }

        System.out.println("[MilvusMode] docker-mode=" + dockerMode
                + " (" + (dockerMode ? "项目容器 rag-milvus, 宿主映射 19531" : "原本地 Milvus 实例") + ")"
                + " uri=" + resolveUri(environment, dockerMode)
                + (explicit != null ? " (MILVUS_URI 强制覆盖)" : ""));
    }

    /** true=项目容器 Milvus（默认）；false=原本地 Milvus。 */
    public static boolean isDockerMode(ConfigurableEnvironment environment) {
        String raw = firstNonBlank(
                environment.getProperty(MODE_PROPERTY),
                environment.getProperty(ENV_MODE),
                "true");
        return Boolean.parseBoolean(raw.trim());
    }

    /**
     * 当前生效地址（只用于日志/回显）：MILVUS_URI &gt; Nacos / yml 配置 &gt; 模式默认值。
     */
    public static String resolveUri(ConfigurableEnvironment environment, boolean dockerMode) {
        String explicit = firstNonBlank(
                environment.getProperty(ENV_URI),
                environment.getProperty(TARGET_URI_PROPERTY));
        if (explicit != null) {
            return normalize(explicit);
        }
        return modeDefaultUri(environment, dockerMode);
    }

    /** 按模式取地址（不含 Nacos / yml 显式值）；无 scheme 时补 http://。 */
    static String modeDefaultUri(ConfigurableEnvironment environment, boolean dockerMode) {
        String modeSpecific = dockerMode
                ? firstNonBlank(environment.getProperty(ENV_DOCKER_URI), environment.getProperty(DOCKER_URI_PROPERTY), DEFAULT_DOCKER_URI)
                : firstNonBlank(environment.getProperty(ENV_EXTERNAL_URI), environment.getProperty(EXTERNAL_URI_PROPERTY), DEFAULT_EXTERNAL_URI);
        return normalize(modeSpecific == null ? DEFAULT_DOCKER_URI : modeSpecific);
    }

    /** Milvus SDK 要求 http(s):// 前缀；容器名/裸地址自动补齐。 */
    public static String normalize(String uri) {
        String trimmed = trimToNull(uri);
        if (trimmed == null) {
            return DEFAULT_DOCKER_URI;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("grpc://")) {
            return trimmed;
        }
        return "http://" + trimmed;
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

    /**
     * 在 config-data（application.yml / Nacos，order=+10）之后执行：
     * 这样 addLast 的兜底默认值排在 Nacos/yml 之后，显式配置可覆盖模式默认值（门禁③热切换）。
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
