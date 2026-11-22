package com.rag.bridge.langchain4j.stream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P15 门禁⑦：流式配置优先级（环境变量 > yml/Nacos > 内置默认）与执行顺序。
 */
class StreamEnvironmentPostProcessorTest {

    private final StreamEnvironmentPostProcessor postProcessor = new StreamEnvironmentPostProcessor();

    private ConfigurableEnvironment process(MockEnvironment environment) {
        postProcessor.postProcessEnvironment(environment, null);
        return environment;
    }

    @Test
    void fillsDefaultsWhenMissing() {
        MockEnvironment environment = new MockEnvironment();
        process(environment);

        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.ENABLED_PROPERTY)).isEqualTo("true");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.CHUNK_SIZE_PROPERTY)).isEqualTo("24");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.MIN_INTERVAL_MS_PROPERTY)).isEqualTo("40");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.THROTTLE_ENABLED_PROPERTY)).isEqualTo("true");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.SSE_TIMEOUT_SECONDS_PROPERTY)).isEqualTo("120");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.TOOL_EVENTS_ENABLED_PROPERTY)).isEqualTo("true");
    }

    @Test
    void explicitYmlWinsOverDefault() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(StreamEnvironmentPostProcessor.CHUNK_SIZE_PROPERTY, "8");
        environment.setProperty(StreamEnvironmentPostProcessor.ENABLED_PROPERTY, "false");
        process(environment);

        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.CHUNK_SIZE_PROPERTY)).isEqualTo("8");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.ENABLED_PROPERTY)).isEqualTo("false");
        assertThat(environment.getPropertySources().contains(StreamEnvironmentPostProcessor.EXPLICIT_SOURCE)).isFalse();
    }

    @Test
    void environmentVariableOverridesYml() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(StreamEnvironmentPostProcessor.CHUNK_SIZE_PROPERTY, "8");
        environment.setProperty("AI_AGENT_STREAM_CHUNK_SIZE", "64");
        environment.setProperty("AI_AGENT_STREAM_ENABLED", "false");
        process(environment);

        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.CHUNK_SIZE_PROPERTY)).isEqualTo("64");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.ENABLED_PROPERTY)).isEqualTo("false");
        assertThat(environment.getPropertySources().contains(StreamEnvironmentPostProcessor.EXPLICIT_SOURCE)).isTrue();
        assertThat(environment.getPropertySources().iterator().next().getName())
                .isEqualTo(StreamEnvironmentPostProcessor.EXPLICIT_SOURCE);
    }

    @Test
    void defaultSourceIsLowestPriority() {
        MockEnvironment environment = new MockEnvironment();
        process(environment);

        String last = null;
        for (PropertySource<?> source : environment.getPropertySources()) {
            last = source.getName();
        }
        assertThat(last).isEqualTo(StreamEnvironmentPostProcessor.DEFAULT_SOURCE);
    }

    @Test
    void runsAfterConfigDataAndBridge() {
        assertThat(postProcessor.getOrder()).isGreaterThan(ConfigDataEnvironmentPostProcessor.ORDER);
        assertThat(postProcessor.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 26);
    }

    @Test
    void fillsP16RouteDefaults() {
        MockEnvironment environment = new MockEnvironment();
        process(environment);

        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.LEGACY_ROUTE_ENABLED_PROPERTY))
                .isEqualTo("true");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.DEBUG_ENABLED_PROPERTY)).isEqualTo("true");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.DEBUG_MAX_ENTRIES_PROPERTY)).isEqualTo("200");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.DEBUG_LIST_LIMIT_PROPERTY)).isEqualTo("50");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.STRESS_MAX_CONCURRENCY_PROPERTY))
                .isEqualTo("8");
    }

    @Test
    void p16EnvironmentVariablesOverrideAndNacosStillWins() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(StreamEnvironmentPostProcessor.LEGACY_ROUTE_ENABLED_PROPERTY, "false");
        environment.setProperty("AI_AGENT_STREAM_LEGACY_ROUTE_ENABLED", "true");
        environment.setProperty("AI_AGENT_STREAM_DEBUG_ENABLED", "false");
        process(environment);

        // 环境变量显式覆盖优先于 yml/Nacos（与 P15 一致）
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.LEGACY_ROUTE_ENABLED_PROPERTY))
                .isEqualTo("true");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.DEBUG_ENABLED_PROPERTY)).isEqualTo("false");
    }

    @Test
    void p16ExplicitValuesAreNotOverwrittenByDefaults() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(StreamEnvironmentPostProcessor.DEBUG_MAX_ENTRIES_PROPERTY, "64");
        environment.setProperty(StreamEnvironmentPostProcessor.DEBUG_ENABLED_PROPERTY, "false");
        process(environment);

        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.DEBUG_MAX_ENTRIES_PROPERTY))
                .isEqualTo("64");
        assertThat(environment.getProperty(StreamEnvironmentPostProcessor.DEBUG_ENABLED_PROPERTY)).isEqualTo("false");
    }
}
