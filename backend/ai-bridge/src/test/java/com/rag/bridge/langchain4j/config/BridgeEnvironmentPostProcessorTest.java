package com.rag.bridge.langchain4j.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P10 门禁②：桥接参数优先级（环境变量覆盖 > yml/Nacos > 内置默认）与执行顺序。
 */
class BridgeEnvironmentPostProcessorTest {

    private final BridgeEnvironmentPostProcessor postProcessor = new BridgeEnvironmentPostProcessor();

    private ConfigurableEnvironment process(MockEnvironment environment) {
        postProcessor.postProcessEnvironment(environment, null);
        return environment;
    }

    @Test
    void fillsDefaultsOnlyWhenMissing() {
        MockEnvironment environment = new MockEnvironment();
        process(environment);

        assertEquals("true", environment.getProperty(BridgeEnvironmentPostProcessor.ENABLED_PROPERTY));
        assertEquals("qwen3-4b:latest", environment.getProperty(BridgeEnvironmentPostProcessor.MODEL_NAME_PROPERTY));
        assertEquals("4096", environment.getProperty(BridgeEnvironmentPostProcessor.MODEL_CONTEXT_WINDOW_PROPERTY));
        assertEquals("3", environment.getProperty(BridgeEnvironmentPostProcessor.FALLBACK_THRESHOLD_PROPERTY));
        assertEquals("30", environment.getProperty(BridgeEnvironmentPostProcessor.FALLBACK_COOLDOWN_PROPERTY));
    }

    @Test
    void ymlValueWinsOverBuiltInDefault() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(BridgeEnvironmentPostProcessor.MODEL_TEMPERATURE_PROPERTY, "0.7");
        environment.setProperty(BridgeEnvironmentPostProcessor.MODEL_CONTEXT_WINDOW_PROPERTY, "8192");
        process(environment);

        assertEquals("0.7", environment.getProperty(BridgeEnvironmentPostProcessor.MODEL_TEMPERATURE_PROPERTY));
        assertEquals("8192", environment.getProperty(BridgeEnvironmentPostProcessor.MODEL_CONTEXT_WINDOW_PROPERTY));
    }

    @Test
    void environmentVariableOverridesYml() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(BridgeEnvironmentPostProcessor.MODEL_TEMPERATURE_PROPERTY, "0.7");
        environment.setProperty("AI_BRIDGE_TEMPERATURE", "0.55");
        environment.setProperty("AI_BRIDGE_ENABLED", "false");
        process(environment);

        assertEquals("0.55", environment.getProperty(BridgeEnvironmentPostProcessor.MODEL_TEMPERATURE_PROPERTY));
        assertEquals("false", environment.getProperty(BridgeEnvironmentPostProcessor.ENABLED_PROPERTY));
        assertTrue(environment.getPropertySources().contains(BridgeEnvironmentPostProcessor.EXPLICIT_SOURCE));
        assertEquals(BridgeEnvironmentPostProcessor.EXPLICIT_SOURCE,
                environment.getPropertySources().iterator().next().getName());
    }

    @Test
    void defaultSourceIsLowestPriority() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(BridgeEnvironmentPostProcessor.MODEL_NAME_PROPERTY, "qwen3-8b");
        process(environment);

        assertTrue(environment.getPropertySources().contains(BridgeEnvironmentPostProcessor.DEFAULT_SOURCE));
        String last = null;
        for (org.springframework.core.env.PropertySource<?> source : environment.getPropertySources()) {
            last = source.getName();
        }
        assertEquals(BridgeEnvironmentPostProcessor.DEFAULT_SOURCE, last);
        assertEquals("qwen3-8b", environment.getProperty(BridgeEnvironmentPostProcessor.MODEL_NAME_PROPERTY));
    }

    @Test
    void runsAfterConfigDataImport() {
        assertTrue(postProcessor.getOrder() > ConfigDataEnvironmentPostProcessor.ORDER);
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 20, postProcessor.getOrder());
    }
}
