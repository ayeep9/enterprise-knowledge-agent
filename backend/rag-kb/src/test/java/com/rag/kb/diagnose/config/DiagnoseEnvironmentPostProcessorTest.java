package com.rag.kb.diagnose.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 诊断配置后置处理器单测（P25 门禁⑤：env 覆盖优先、默认值最低优先级、order）。 */
class DiagnoseEnvironmentPostProcessorTest {

    private final DiagnoseEnvironmentPostProcessor processor = new DiagnoseEnvironmentPostProcessor();

    @Test
    void addsDefaultsAtLowestPriority() {
        ConfigurableEnvironment env = new MockEnvironment();
        processor.postProcessEnvironment(env, null);
        assertEquals("false", env.getProperty("rag.diagnose.enabled"));
        assertEquals("5", env.getProperty("rag.diagnose.window-minutes"));
        assertEquals("60", env.getProperty("rag.diagnose.dedupe-seconds"));
        assertEquals("3000", env.getProperty("rag.alarm.push.timeout-ms"));
        PropertySource<?> last = env.getPropertySources().stream().reduce((a, b) -> b).orElse(null);
        assertNotNull(last);
        assertEquals("diagnoseDefaults", last.getName());
    }

    @Test
    void explicitConfigBeatsDefaults() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("rag.diagnose.window-minutes", "15");
        env.setProperty("rag.diagnose.enabled", "true");
        processor.postProcessEnvironment(env, null);
        assertEquals("15", env.getProperty("rag.diagnose.window-minutes"));
        assertEquals("true", env.getProperty("rag.diagnose.enabled"));
    }

    @Test
    void envVariablesOverrideEverything() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("rag.diagnose.enabled", "true");
        env.setProperty("RAG_DIAGNOSE_ENABLED", "false");
        env.setProperty("RAG_ALARM_PUSH_ENABLED", "true");
        env.setProperty("RAG_DIAGNOSE_MAX_OPEN_TICKETS", "7");
        processor.postProcessEnvironment(env, null);
        assertEquals("false", env.getProperty("rag.diagnose.enabled"));
        assertEquals("true", env.getProperty("rag.alarm.push.enabled"));
        assertEquals("7", env.getProperty("rag.diagnose.max-open-tickets"));
        PropertySource<?> first = env.getPropertySources().stream().findFirst().orElse(null);
        assertNotNull(first);
        assertEquals(DiagnoseEnvironmentPostProcessor.ENV_SOURCE_NAME, first.getName());
    }

    @Test
    void orderIsAfterEvaluationPostProcessor() {
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 42, processor.getOrder());
        assertTrue(processor.getOrder() > Ordered.HIGHEST_PRECEDENCE + 40);
    }
}
