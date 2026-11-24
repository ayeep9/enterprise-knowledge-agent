package com.rag.agent.engine;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P26 门禁②：引擎模式热切换配置单测（读 Environment，不重建 Bean）。
 */
class AgentEngineSettingsTest {

    @Test
    void normalize_supportsAliasesAndSafeDefaults() {
        assertEquals(AgentEngineSettings.MODE_SELF_BUILT, AgentEngineSettings.normalize("SELF_BUILT"));
        assertEquals(AgentEngineSettings.MODE_SELF_BUILT, AgentEngineSettings.normalize(" legacy "));
        assertEquals(AgentEngineSettings.MODE_SELF_BUILT, AgentEngineSettings.normalize("state-machine"));
        assertEquals(AgentEngineSettings.MODE_SELF_BUILT, AgentEngineSettings.normalize("Main-Agent"));
        assertEquals(AgentEngineSettings.MODE_SPRING_AI, AgentEngineSettings.normalize("spring-ai"));
        assertEquals(AgentEngineSettings.MODE_SPRING_AI, AgentEngineSettings.normalize("ReactAgent"));
        assertEquals(AgentEngineSettings.MODE_SPRING_AI, AgentEngineSettings.normalize(null));
        assertEquals(AgentEngineSettings.MODE_SPRING_AI, AgentEngineSettings.normalize("   "));
        assertEquals(AgentEngineSettings.MODE_SPRING_AI, AgentEngineSettings.normalize("unknown-mode"));
    }

    @Test
    void engineMode_readsEnvironmentEveryCall_hotSwitch() {
        MockEnvironment env = new MockEnvironment();
        AgentEngineSettings settings = new AgentEngineSettings(env);
        assertEquals(AgentEngineSettings.MODE_SPRING_AI, settings.engineMode(), "默认主线");

        // 模拟 Nacos 配置刷新：只改 Environment，不重建 Bean
        env.setProperty(AgentEngineSettings.KEY_MODE, "self-built");
        assertEquals(AgentEngineSettings.MODE_SELF_BUILT, settings.engineMode(), "刷新后下一次调用即生效");

        env.setProperty(AgentEngineSettings.KEY_MODE, "spring-ai-alibaba");
        assertEquals(AgentEngineSettings.MODE_SPRING_AI, settings.engineMode());
    }

    @Test
    void switches_defaultTrueAndCanBeDisabledForRollback() {
        MockEnvironment env = new MockEnvironment();
        AgentEngineSettings settings = new AgentEngineSettings(env);
        assertTrue(settings.springAiEnabled());
        assertTrue(settings.fallbackEnabled());

        env.setProperty(AgentEngineSettings.KEY_SPRING_AI_ENABLED, "false");
        env.setProperty(AgentEngineSettings.KEY_FALLBACK_ENABLED, "false");
        assertFalse(settings.springAiEnabled());
        assertFalse(settings.fallbackEnabled());
    }
}
