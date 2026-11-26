package com.rag.agent.modelpool;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P28 门禁①：模型池配置读取与热刷新单测（Binder 重绑，不重建 Bean）。
 */
class ModelRouteSettingsTest {

    private static final String SA = "spring-ai-alibaba";

    @Test
    void defaultsKeepSingleModelBehaviour() {
        ModelRouteSettings s = new ModelRouteSettings(new MockEnvironment());
        assertTrue(s.enabled(), "默认开启路由（未配置模型池=直连）");
        assertTrue(s.pool(SA).isEmpty());
        assertEquals(3, s.breaker().getFailureThreshold());
        assertEquals(30, s.breaker().getOpenSeconds());
        assertEquals(60000L, s.breaker().getTimeoutMs());
        assertTrue(s.stickyRules().isEmpty());
    }

    @Test
    void enabledSwitchIsHotAfterCacheTtl() throws Exception {
        MockEnvironment env = new MockEnvironment();
        ModelRouteSettings s = new ModelRouteSettings(env);
        assertTrue(s.enabled());
        env.setProperty(ModelRouteSettings.KEY_ENABLED, "false");
        Thread.sleep(1100L);
        assertFalse(s.enabled(), "门禁①：改配置后 4s 内生效（缓存 TTL 1s）");
    }

    @Test
    void poolAndBreakerBindFromEnvironment() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("rag.model.route.pools." + SA + "[0].id", "m1");
        env.setProperty("rag.model.route.pools." + SA + "[0].model", "qwen3-4b:latest");
        env.setProperty("rag.model.route.pools." + SA + "[0].weight", "70");
        env.setProperty("rag.model.route.breaker.failure-threshold", "5");
        env.setProperty("rag.model.route.health-interval-seconds", "2");
        ModelRouteSettings s = new ModelRouteSettings(env);
        assertEquals(1, s.pool(SA).size());
        assertEquals("m1", s.pool(SA).get(0).getId());
        assertEquals(70, s.pool(SA).get(0).getWeight());
        assertEquals(5, s.breaker().getFailureThreshold());
        assertEquals(5, s.healthIntervalSeconds(), "健康探测周期下限 5s");
    }

    @Test
    void stickyRulesBind() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("rag.model.route.sticky[0].name", "vip");
        env.setProperty("rag.model.route.sticky[0].model-id", "backup");
        env.setProperty("rag.model.route.sticky[0].user-ids[0]", "alice");
        env.setProperty("rag.model.route.sticky[0].spaces[0]", "kb-1");
        ModelRouteSettings s = new ModelRouteSettings(env);
        assertEquals(1, s.stickyRules().size());
        assertEquals("backup", s.stickyRules().get(0).getModelId());
        assertEquals("alice", s.stickyRules().get(0).getUserIds().get(0));
    }

    @Test
    void invalidValueFallsBackToDefaults() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("rag.model.route.health-interval-seconds", "not-a-number");
        ModelRouteSettings s = new ModelRouteSettings(env);
        assertTrue(s.enabled(), "绑定失败时按默认配置，等价单模型直连");
        assertEquals(30, s.healthIntervalSeconds());
    }
}
