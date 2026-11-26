package com.rag.agent.modelpool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P28 门禁①③②：路由策略单测（关闭回退、权重分流、标签路由、双引擎隔离、手动切流、降级）。
 */
class ModelRouteServiceTest {

    private static final String SA = "spring-ai-alibaba";
    private static final String SB = "self-built";

    private ModelPoolRegistry registry;
    private ModelCircuitBreaker breaker;

    @AfterEach
    void cleanup() {
        ModelRouteContext.clear();
    }

    private ModelRouteService service(MockEnvironment env) {
        registry = mock(ModelPoolRegistry.class);
        when(registry.isAvailable(anyString(), anyString())).thenReturn(true);
        when(registry.manualOverride(anyString())).thenReturn(null);
        breaker = mock(ModelCircuitBreaker.class);
        when(breaker.allowRequest(anyString(), anyString())).thenReturn(true);
        return new ModelRouteService(new ModelRouteSettings(env), registry, breaker);
    }

    private MockEnvironment twoModelEnv() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("rag.model.route.pools." + SA + "[0].id", "main");
        env.setProperty("rag.model.route.pools." + SA + "[0].model", "qwen-main");
        env.setProperty("rag.model.route.pools." + SA + "[0].weight", "70");
        env.setProperty("rag.model.route.pools." + SA + "[0].priority", "0");
        env.setProperty("rag.model.route.pools." + SA + "[1].id", "backup");
        env.setProperty("rag.model.route.pools." + SA + "[1].model", "qwen-backup");
        env.setProperty("rag.model.route.pools." + SA + "[1].weight", "30");
        env.setProperty("rag.model.route.pools." + SA + "[1].priority", "1");
        env.setProperty("rag.model.route.pools." + SB + "[0].id", "sb-only");
        env.setProperty("rag.model.route.pools." + SB + "[0].model", "qwen-sb");
        env.setProperty("rag.model.route.pools." + SB + "[0].weight", "100");
        return env;
    }

    @Test
    void disabledSwitchFallsBackToSingleModel() {
        MockEnvironment env = twoModelEnv();
        env.setProperty("rag.model.route.enabled", "false");
        ModelRouteService svc = service(env);
        RouteDecision d = svc.decide(SA);
        assertEquals(ModelRouteService.STATUS_DISABLED, d.status());
        assertFalse(d.routed(), "关闭开关必须回退原有单模型直连");
    }

    @Test
    void emptyPoolFallsBackToDefaultModel() {
        ModelRouteService svc = service(new MockEnvironment());
        RouteDecision d = svc.decide(SA);
        assertEquals(ModelRouteService.STATUS_DEFAULT, d.status());
        assertFalse(d.routed());
    }

    @Test
    void weightDistributionApproximatesConfiguredRatio() {
        ModelRouteService svc = service(twoModelEnv());
        int main = 0;
        int total = 2000;
        for (int i = 0; i < total; i++) {
            RouteDecision d = svc.decide(SA);
            assertEquals(ModelRouteService.STATUS_OK, d.status());
            if ("main".equals(d.modelId())) {
                main++;
            }
        }
        double ratio = (double) main / total;
        assertTrue(ratio > 0.62 && ratio < 0.78, "70/30 权重下主模型占比应在 62%~78%，实际 " + ratio);
    }

    @Test
    void enginePoolsAreIsolated() {
        ModelRouteService svc = service(twoModelEnv());
        for (int i = 0; i < 50; i++) {
            assertEquals("sb-only", svc.decide(SB).modelId(), "门禁②：self-built 只能取自己的池");
            assertTrue(List.of("main", "backup").contains(svc.decide(SA).modelId()));
        }
    }

    @Test
    void stickyRuleBindsUserToModel() {
        MockEnvironment env = twoModelEnv();
        env.setProperty("rag.model.route.sticky[0].name", "vip-alice");
        env.setProperty("rag.model.route.sticky[0].model-id", "backup");
        env.setProperty("rag.model.route.sticky[0].user-ids[0]", "alice");
        ModelRouteService svc = service(env);
        ModelRouteContext.set("alice", "99", null);
        for (int i = 0; i < 20; i++) {
            RouteDecision d = svc.decide(SA);
            assertEquals("backup", d.modelId());
            assertEquals(ModelRouteService.STATUS_STICKY, d.status());
        }
        ModelRouteContext.clear();
        ModelRouteContext.set("bob", "99", null);
        boolean hitMain = false;
        for (int i = 0; i < 100 && !hitMain; i++) {
            hitMain = "main".equals(svc.decide(SA).modelId());
        }
        assertTrue(hitMain, "非标签用户走权重分流");
    }

    @Test
    void manualSwitchWinsOverWeight() {
        ModelRouteService svc = service(twoModelEnv());
        when(registry.manualOverride(SA)).thenReturn("backup");
        RouteDecision d = svc.decide(SA);
        assertEquals("backup", d.modelId());
        assertEquals(ModelRouteService.STATUS_MANUAL, d.status());
    }

    @Test
    void allUnavailableDegradesByPriority() {
        MockEnvironment env = twoModelEnv();
        ModelRouteService svc = service(env);
        when(registry.isAvailable(anyString(), anyString())).thenReturn(false);
        RouteDecision d = svc.decide(SA);
        assertEquals(ModelRouteService.STATUS_DEGRADED, d.status());
        assertEquals("main", d.modelId(), "降级按 priority 最小者");
        assertTrue(d.routed());
    }

    @Test
    void fallbackExcludesFailedModel() {
        ModelRouteService svc = service(twoModelEnv());
        RouteDecision d = svc.decideFallback(SA, "main");
        assertEquals("backup", d.modelId());
        assertEquals(ModelRouteService.STATUS_FALLBACK, d.status());
        assertEquals("backup", d.modelId());
        Map<String, Object> unused = Map.of();
        assertTrue(unused.isEmpty());
    }

    @Test
    void fallbackReturnsNullWhenRoutingDisabled() {
        MockEnvironment env = twoModelEnv();
        env.setProperty("rag.model.route.enabled", "false");
        ModelRouteService svc = service(env);
        assertEquals(null, svc.decideFallback(SA, "main"));
    }
}
