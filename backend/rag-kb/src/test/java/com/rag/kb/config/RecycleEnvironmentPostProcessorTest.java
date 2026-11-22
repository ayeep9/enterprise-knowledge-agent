package com.rag.kb.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * P18 回收站环境后置处理器单测（门禁⑥）：
 * 默认值只 addLast（不压 Nacos/yml）、AI_KB_RECYCLE_* 环境变量 addFirst 强制覆盖、order 晚于 P17。
 */
class RecycleEnvironmentPostProcessorTest {

    private final RecycleEnvironmentPostProcessor pp = new RecycleEnvironmentPostProcessor();

    @Test
    @DisplayName("order = HIGHEST_PRECEDENCE + 30（晚于 P17 的 +28 与 ConfigData 的 +10）")
    void orderIsLateEnough() {
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 30, pp.getOrder());
    }

    @Test
    @DisplayName("无任何配置时补齐默认值")
    void fillsDefaults() {
        MockEnvironment env = new MockEnvironment();

        pp.postProcessEnvironment(env, new SpringApplication());

        assertEquals("true", env.getProperty("ai.kb.recycle.enabled"));
        assertEquals("604800", env.getProperty("ai.kb.recycle.ttl-seconds"));
        assertEquals("50", env.getProperty("ai.kb.recycle.max-batch"));
        assertEquals("5", env.getProperty("ai.kb.recycle.max-snapshots"));
        assertNotNull(env.getPropertySources().get("kbRecycleDefaults"));
    }

    @Test
    @DisplayName("yml/Nacos 显式值（addFirst）不会被默认值压住")
    void doesNotOverrideExplicitConfig() {
        MockEnvironment env = new MockEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("nacos", Map.of(
                "ai.kb.recycle.max-batch", 7,
                "ai.kb.recycle.ttl-seconds", 3600)));

        pp.postProcessEnvironment(env, new SpringApplication());

        assertEquals("7", env.getProperty("ai.kb.recycle.max-batch"));
        assertEquals("3600", env.getProperty("ai.kb.recycle.ttl-seconds"));
    }

    @Test
    @DisplayName("AI_KB_RECYCLE_* 环境变量以最高优先级覆盖")
    void envVariablesWin() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("AI_KB_RECYCLE_ENABLED", "false");
        env.setProperty("AI_KB_RECYCLE_MAX_BATCH", "3");

        pp.postProcessEnvironment(env, new SpringApplication());

        assertEquals("false", env.getProperty("ai.kb.recycle.enabled"));
        assertEquals("3", env.getProperty("ai.kb.recycle.max-batch"));
        assertNotNull(env.getPropertySources().get("kbRecycleEnvOverrides"));
        assertNull(env.getPropertySources().get("kbRecycleEnvOverridesMissing"));
    }
}
