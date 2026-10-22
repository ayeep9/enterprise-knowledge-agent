package com.rag.common.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/** P7：Milvus 双模式开关（项目容器 / 原本地实例）解析单测。 */
class MilvusModeEnvironmentPostProcessorTest {

    private final MilvusModeEnvironmentPostProcessor processor = new MilvusModeEnvironmentPostProcessor();

    private MockEnvironment process(MockEnvironment environment) {
        processor.postProcessEnvironment(environment, new SpringApplication());
        return environment;
    }

    @Test
    @DisplayName("默认走项目容器 Milvus：docker-mode=true，uri=http://127.0.0.1:19531")
    void defaultIsDockerMode() {
        MockEnvironment env = process(new MockEnvironment());

        assertThat(env.getProperty("milvus.docker-mode")).isEqualTo("true");
        assertThat(env.getProperty("rag.milvus.uri")).isEqualTo("http://127.0.0.1:19531");
        assertThat(env.getProperty("milvus.active.uri")).isEqualTo("http://127.0.0.1:19531");
    }

    @Test
    @DisplayName("切换本地 Milvus：MILVUS_DOCKER_MODE=false → uri=http://127.0.0.1:19530")
    void externalModeSwitchesUri() {
        MockEnvironment env = process(new MockEnvironment().withProperty("MILVUS_DOCKER_MODE", "false"));

        assertThat(env.getProperty("milvus.docker-mode")).isEqualTo("false");
        assertThat(env.getProperty("rag.milvus.uri")).isEqualTo("http://127.0.0.1:19530");
    }

    @Test
    @DisplayName("系统属性 -Dmilvus.docker-mode=false 同样生效")
    void systemPropertyModeWins() {
        MockEnvironment env = process(new MockEnvironment().withProperty("milvus.docker-mode", "false"));

        assertThat(env.getProperty("milvus.docker-mode")).isEqualTo("false");
        assertThat(env.getProperty("rag.milvus.uri")).isEqualTo("http://127.0.0.1:19530");
    }

    @Test
    @DisplayName("显式 MILVUS_URI 优先于模式地址（两种模式都可强制指定）")
    void explicitUriWins() {
        MockEnvironment dockerEnv = process(new MockEnvironment()
                .withProperty("MILVUS_URI", "http://10.0.0.8:19530"));
        MockEnvironment localEnv = process(new MockEnvironment()
                .withProperty("MILVUS_URI", "http://10.0.0.9:19530")
                .withProperty("MILVUS_DOCKER_MODE", "false"));

        assertThat(dockerEnv.getProperty("rag.milvus.uri")).isEqualTo("http://10.0.0.8:19530");
        assertThat(localEnv.getProperty("rag.milvus.uri")).isEqualTo("http://10.0.0.9:19530");
    }

    @Test
    @DisplayName("容器内进程用 MILVUS_DOCKER_URI 指向 rag-milvus:19530")
    void dockerUriOverridableForInContainer() {
        MockEnvironment env = process(new MockEnvironment()
                .withProperty("MILVUS_DOCKER_URI", "http://rag-milvus:19530"));

        assertThat(env.getProperty("rag.milvus.uri")).isEqualTo("http://rag-milvus:19530");
    }

    @Test
    @DisplayName("本地模式地址可用 MILVUS_EXTERNAL_URI 自定义")
    void externalUriOverridable() {
        MockEnvironment env = process(new MockEnvironment()
                .withProperty("MILVUS_DOCKER_MODE", "false")
                .withProperty("MILVUS_EXTERNAL_URI", "192.168.1.30:19530"));

        assertThat(env.getProperty("rag.milvus.uri")).isEqualTo("http://192.168.1.30:19530");
    }

    @Test
    @DisplayName("裸地址自动补 http:// 前缀（Milvus SDK 要求 scheme）")
    void bareAddressGetsScheme() {
        assertThat(MilvusModeEnvironmentPostProcessor.normalize("127.0.0.1:19531"))
                .isEqualTo("http://127.0.0.1:19531");
        assertThat(MilvusModeEnvironmentPostProcessor.normalize("http://rag-milvus:19530"))
                .isEqualTo("http://rag-milvus:19530");
        assertThat(MilvusModeEnvironmentPostProcessor.normalize("https://milvus.example.com:19530"))
                .isEqualTo("https://milvus.example.com:19530");
    }

    @Test
    @DisplayName("Nacos / yml 显式配置的 rag.milvus.uri 优先于模式默认值（门禁③：可热切换）")
    void explicitConfigWinsOverModeDefault() {
        MockEnvironment env = new MockEnvironment().withProperty("rag.milvus.uri", "http://10.0.0.9:19530");
        process(env);

        assertThat(env.getProperty("rag.milvus.uri")).isEqualTo("http://10.0.0.9:19530");
        assertThat(env.getProperty("milvus.active.uri")).isEqualTo("http://10.0.0.9:19530");
    }

    @Test
    @DisplayName("兜底默认值以最低优先级追加（不抢占 Nacos / application.yml 的属性源）")
    void fallbackUsesLowestPrecedence() {
        MockEnvironment env = new MockEnvironment();
        process(env);

        var sources = env.getPropertySources();
        assertThat(sources.iterator().hasNext()).isTrue();
        String last = null;
        for (var ps : sources) {
            last = ps.getName();
        }
        assertThat(last).isEqualTo(MilvusModeEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
    }

    @Test
    @DisplayName("MILVUS_URI 强制覆盖时置于属性源首位，压过 yml 静态值")
    void explicitEnvUriHasHighestPrecedence() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("rag.milvus.uri", "http://10.0.0.9:19530")
                .withProperty("MILVUS_URI", "http://10.0.0.8:19530");
        process(env);

        assertThat(env.getPropertySources().iterator().next().getName())
                .isEqualTo(MilvusModeEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
        assertThat(env.getProperty("rag.milvus.uri")).isEqualTo("http://10.0.0.8:19530");
    }

    @Test
    @DisplayName("在 config-data（application.yml / Nacos）之后执行（order = HIGHEST_PRECEDENCE + 20）")
    void orderIsAfterConfigData() {
        assertThat(processor.getOrder()).isEqualTo(Integer.MIN_VALUE + 20);
        assertThat(processor.getOrder())
                .isGreaterThan(ConfigDataEnvironmentPostProcessor.ORDER);
        assertThat(processor.getOrder())
                .isGreaterThan(new NacosModeEnvironmentPostProcessor().getOrder());
    }
}
