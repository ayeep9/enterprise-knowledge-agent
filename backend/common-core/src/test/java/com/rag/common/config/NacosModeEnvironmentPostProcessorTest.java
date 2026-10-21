package com.rag.common.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/** P6：Nacos 双模式开关（docker 容器 / 外部独立）解析单测。 */
class NacosModeEnvironmentPostProcessorTest {

    private final NacosModeEnvironmentPostProcessor processor = new NacosModeEnvironmentPostProcessor();

    private MockEnvironment process(MockEnvironment environment) {
        processor.postProcessEnvironment(environment, new SpringApplication());
        return environment;
    }

    @Test
    @DisplayName("默认走容器 Nacos：docker-mode=true，地址 127.0.0.1:18848")
    void defaultIsDockerMode() {
        MockEnvironment env = process(new MockEnvironment());

        assertThat(env.getProperty("nacos.docker-mode")).isEqualTo("true");
        assertThat(env.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("127.0.0.1:18848");
        assertThat(env.getProperty("sentinel.nacos.server-addr")).isEqualTo("127.0.0.1:18848");
        assertThat(env.getProperty("nacos.active.addr")).isEqualTo("127.0.0.1:18848");
    }

    @Test
    @DisplayName("切换外部 Nacos：NACOS_DOCKER_MODE=false → 地址 127.0.0.1:8848")
    void externalModeSwitchesAddress() {
        MockEnvironment env = process(new MockEnvironment().withProperty("NACOS_DOCKER_MODE", "false"));

        assertThat(env.getProperty("nacos.docker-mode")).isEqualTo("false");
        assertThat(env.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("127.0.0.1:8848");
        assertThat(env.getProperty("sentinel.nacos.server-addr")).isEqualTo("127.0.0.1:8848");
    }

    @Test
    @DisplayName("系统属性 -Dnacos.docker-mode=false 同样生效")
    void systemPropertyModeWins() {
        MockEnvironment env = process(new MockEnvironment().withProperty("nacos.docker-mode", "false"));

        assertThat(env.getProperty("nacos.docker-mode")).isEqualTo("false");
        assertThat(env.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("127.0.0.1:8848");
    }

    @Test
    @DisplayName("显式 NACOS_SERVER_ADDR 覆盖模式地址（兼容旧用法，可指向容器内网 rag-nacos:8848）")
    void explicitServerAddrWins() {
        MockEnvironment dockerEnv = process(new MockEnvironment()
                .withProperty("NACOS_SERVER_ADDR", "rag-nacos:8848"));
        MockEnvironment externalEnv = process(new MockEnvironment()
                .withProperty("NACOS_SERVER_ADDR", "10.0.0.9:8848")
                .withProperty("NACOS_DOCKER_MODE", "false"));

        assertThat(dockerEnv.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("rag-nacos:8848");
        assertThat(externalEnv.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("10.0.0.9:8848");
    }

    @Test
    @DisplayName("外部 Nacos 地址可用 NACOS_EXTERNAL_ADDR 自定义")
    void externalAddressOverridable() {
        MockEnvironment env = process(new MockEnvironment()
                .withProperty("NACOS_DOCKER_MODE", "false")
                .withProperty("NACOS_EXTERNAL_ADDR", "192.168.1.20:8848"));

        assertThat(env.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("192.168.1.20:8848");
    }

    @Test
    @DisplayName("容器地址可用 NACOS_DOCKER_ADDR 覆盖（容器内跑服务时指向 rag-nacos:8848）")
    void dockerAddressOverridable() {
        MockEnvironment env = process(new MockEnvironment()
                .withProperty("NACOS_DOCKER_ADDR", "rag-nacos:8848"));

        assertThat(env.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("rag-nacos:8848");
    }

    @Test
    @DisplayName("属性源置于首位，覆盖 application.yml 中的默认占位值")
    void propertySourceHasHighestPrecedence() {
        MockEnvironment env = new MockEnvironment().withProperty("spring.cloud.nacos.server-addr", "localhost:18848");
        process(env);

        assertThat(env.getPropertySources().iterator().next().getName())
                .isEqualTo(NacosModeEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
        assertThat(env.getProperty("spring.cloud.nacos.server-addr")).isEqualTo("127.0.0.1:18848");
    }

    @Test
    @DisplayName("先于 config-data 导入执行（order = HIGHEST_PRECEDENCE + 5）")
    void orderIsBeforeConfigData() {
        assertThat(processor.getOrder()).isEqualTo(Integer.MIN_VALUE + 5);
    }
}
