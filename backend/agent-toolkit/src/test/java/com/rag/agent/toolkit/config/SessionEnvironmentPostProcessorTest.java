package com.rag.agent.toolkit.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话配置后置处理器单测（P13）：默认值、环境变量覆盖、优先级、顺序。
 */
class SessionEnvironmentPostProcessorTest {

    private static StandardEnvironment env() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        return environment;
    }

    @Test
    void defaultsAreAppliedWhenNothingConfigured() {
        StandardEnvironment environment = env();
        new SessionEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("ai.agent.toolkit.session.enabled")).isEqualTo("true");
        assertThat(environment.getProperty("ai.agent.toolkit.session.ttl-seconds")).isEqualTo("604800");
        assertThat(environment.getProperty("ai.agent.toolkit.session.compress-threshold")).isEqualTo("3000");
        assertThat(environment.getProperty("ai.agent.toolkit.session.max-message-count")).isEqualTo("50");
        assertThat(environment.getProperty("ai.agent.toolkit.session.compress-timeout-ms")).isEqualTo("8000");
    }

    @Test
    void explicitConfigWinsOverDefaults() {
        StandardEnvironment environment = env();
        environment.getPropertySources().addFirst(new MapPropertySource("applicationYml",
                Map.of("ai.agent.toolkit.session.ttl-seconds", "120")));
        new SessionEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("ai.agent.toolkit.session.ttl-seconds")).isEqualTo("120");
    }

    @Test
    void envVariableOverridesEverything() {
        StandardEnvironment environment = env();
        environment.getPropertySources().addFirst(new MapPropertySource("applicationYml",
                Map.of("ai.agent.toolkit.session.enabled", "true")));
        environment.getPropertySources().addFirst(new MapPropertySource("envVars",
                Map.of("AI_AGENT_TOOLKIT_SESSION_ENABLED", "false")));
        new SessionEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("ai.agent.toolkit.session.enabled")).isEqualTo("false");
    }

    @Test
    void orderRunsAfterConfigDataAndToolkit() {
        SessionEnvironmentPostProcessor processor = new SessionEnvironmentPostProcessor();
        assertThat(processor.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 24);
        assertThat(processor.getOrder()).isGreaterThan(new ToolkitEnvironmentPostProcessor().getOrder());
    }
}