package com.rag.agent.toolkit.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Iterator;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ToolkitEnvironmentPostProcessor 单测（P11 门禁②配置优先级基础）。
 */
class ToolkitEnvironmentPostProcessorTest {

    private final ToolkitEnvironmentPostProcessor processor = new ToolkitEnvironmentPostProcessor();

    @Test
    void defaultsAreAddedAtLowestPrecedence() {
        MockEnvironment environment = new MockEnvironment();
        processor.postProcessEnvironment(environment, null);

        assertThat(environment.getProperty("ai.agent.toolkit.enabled")).isEqualTo("true");
        assertThat(environment.getProperty("ai.agent.toolkit.scan-packages")).isEqualTo("com.rag");
        assertThat(environment.getProperty("ai.agent.toolkit.rate-limit.default-per-minute")).isEqualTo("60");
        assertThat(environment.getProperty("ai.agent.toolkit.rate-limit.per-user")).isEqualTo("true");
        assertThat(environment.getProperty("ai.agent.toolkit.log.max-chars")).isEqualTo("120");
        assertThat(environment.getProperty("ai.agent.toolkit.demo.enabled")).isEqualTo("true");
        assertThat(environment.getProperty("ai.agent.toolkit.demo.max-tool-invocations")).isEqualTo("4");
        assertThat(environment.getProperty("ai.agent.toolkit.demo.max-memory-messages")).isEqualTo("10");
        assertThat(lastSourceName(environment)).isEqualTo("agentToolkitDefaults");
    }

    @Test
    void explicitEnvironmentVariableOverridesEverything() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("AI_AGENT_TOOLKIT_ENABLED", "false")
                .withProperty("AI_AGENT_TOOLKIT_RPM", "5");

        processor.postProcessEnvironment(environment, null);

        assertThat(environment.getProperty("ai.agent.toolkit.enabled")).isEqualTo("false");
        assertThat(environment.getProperty("ai.agent.toolkit.rate-limit.default-per-minute")).isEqualTo("5");
        assertThat(firstSourceName(environment)).isEqualTo("agentToolkitEnvOverrides");
    }

    @Test
    void explicitNacosOrYamlValueWinsOverDefaults() {
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("nacos-rag-gateway.yaml", Map.of("ai.agent.toolkit.enabled", "false")));

        processor.postProcessEnvironment(environment, null);

        assertThat(environment.getProperty("ai.agent.toolkit.enabled")).isEqualTo("false");
        assertThat(lastSourceName(environment)).isEqualTo("agentToolkitDefaults");
    }

    @Test
    void orderRunsAfterConfigData() {
        assertThat(processor).isInstanceOf(EnvironmentPostProcessor.class);
        assertThat(processor.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 22);
        assertThat(processor.getOrder()).isGreaterThan(ConfigDataEnvironmentPostProcessor.ORDER);
    }

    private String firstSourceName(ConfigurableEnvironment environment) {
        Iterator<PropertySource<?>> it = environment.getPropertySources().iterator();
        return it.hasNext() ? it.next().getName() : null;
    }

    private String lastSourceName(ConfigurableEnvironment environment) {
        Iterator<PropertySource<?>> it = environment.getPropertySources().iterator();
        String last = null;
        while (it.hasNext()) {
            last = it.next().getName();
        }
        return last;
    }
}
