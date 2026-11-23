package com.rag.kb.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 评估 EPP 单测（P23 门禁⑥：环境变量强制覆盖 / 默认值不压 Nacos）。
 */
class EvaluationEnvironmentPostProcessorTest {

    private final EvaluationEnvironmentPostProcessor processor = new EvaluationEnvironmentPostProcessor();

    @Test
    void envOverridesTakeHighestPrecedence() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(EvaluationEnvironmentPostProcessor.ENV_SAMPLE_RATE, "0.5");
        env.setProperty(EvaluationEnvironmentPostProcessor.ENV_ENABLED, "true");
        processor.postProcessEnvironment(env, null);

        assertEquals("0.5", env.getProperty(EvaluationEnvironmentPostProcessor.SAMPLE_RATE));
        assertEquals("true", env.getProperty(EvaluationEnvironmentPostProcessor.ENABLED));
        assertNotNull(env.getPropertySources().get(EvaluationEnvironmentPostProcessor.ENV_SOURCE_NAME));
        assertTrue(env.getPropertySources().iterator().next().getName()
                .equals(EvaluationEnvironmentPostProcessor.ENV_SOURCE_NAME));
    }

    @Test
    void defaultsAppliedWhenNothingConfigured() {
        MockEnvironment env = new MockEnvironment();
        processor.postProcessEnvironment(env, null);

        assertEquals("false", env.getProperty(EvaluationEnvironmentPostProcessor.ENABLED));
        assertEquals("0.1", env.getProperty(EvaluationEnvironmentPostProcessor.SAMPLE_RATE));
        assertNotNull(env.getPropertySources().get(EvaluationEnvironmentPostProcessor.DEFAULT_SOURCE_NAME));
    }

    @Test
    void explicitNacosPropertyIsNotShadowedByDefaults() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(EvaluationEnvironmentPostProcessor.ENABLED, "true");
        env.setProperty(EvaluationEnvironmentPostProcessor.SAMPLE_RATE, "0.8");
        processor.postProcessEnvironment(env, null);

        assertEquals("true", env.getProperty(EvaluationEnvironmentPostProcessor.ENABLED));
        assertEquals("0.8", env.getProperty(EvaluationEnvironmentPostProcessor.SAMPLE_RATE));
    }

    @Test
    void defaultsAreLastButOverridesFirst() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(EvaluationEnvironmentPostProcessor.ENV_QUEUE_SIZE, "64");
        processor.postProcessEnvironment(env, null);

        ConfigurableEnvironment configured = env;
        assertNotNull(configured.getPropertySources().get(EvaluationEnvironmentPostProcessor.DEFAULT_SOURCE_NAME));
        assertEquals("64", configured.getProperty(EvaluationEnvironmentPostProcessor.QUEUE_SIZE));
    }

    @Test
    void orderRunsAfterExperimentPostProcessor() {
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 40, processor.getOrder());
        assertTrue(processor.getOrder() > Ordered.HIGHEST_PRECEDENCE + 38);
    }

    @Test
    void blankEnvValueDoesNotOverride() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty(EvaluationEnvironmentPostProcessor.ENV_SAMPLE_RATE, "   ");
        processor.postProcessEnvironment(env, null);

        assertEquals("0.1", env.getProperty(EvaluationEnvironmentPostProcessor.SAMPLE_RATE));
        assertFalse(env.getPropertySources().contains(EvaluationEnvironmentPostProcessor.ENV_SOURCE_NAME));
    }
}
