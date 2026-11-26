package com.rag.agent.modelpool;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * P28 门禁④：单机熔断器行为单测（连续失败/半开/恢复/引擎隔离）。
 */
class ModelCircuitBreakerTest {

    private static final String SA = "spring-ai-alibaba";
    private static final String SB = "self-built";

    @SuppressWarnings("unchecked")
    private ModelCircuitBreaker breaker(String... kv) {
        MockEnvironment env = new MockEnvironment();
        for (int i = 0; i < kv.length; i += 2) {
            env.setProperty(kv[i], kv[i + 1]);
        }
        ObjectProvider<ApplicationEventPublisher> publisher = mock(ObjectProvider.class);
        return new ModelCircuitBreaker(new ModelRouteSettings(env), publisher);
    }

    @Test
    void consecutiveFailuresOpenTheCircuit_andBlockRequests() {
        ModelCircuitBreaker cb = breaker("rag.model.route.breaker.failure-threshold", "3");
        assertTrue(cb.allowRequest(SA, "m1"));
        cb.onFailure(SA, "m1", "timeout");
        cb.onFailure(SA, "m1", "timeout");
        assertTrue(cb.allowRequest(SA, "m1"), "未达阈值仍放行");
        cb.onFailure(SA, "m1", "timeout");
        assertEquals(ModelCircuitBreaker.State.OPEN, cb.state(SA, "m1"));
        assertFalse(cb.allowRequest(SA, "m1"), "熔断打开后拒绝调用");
        assertEquals(2, cb.stateCode(SA, "m1"));
    }

    @Test
    void successResetsConsecutiveFailures() {
        // 放大窗口，避免历史失败残留触发"窗口失败率"分支（本用例只验证连续失败计数清零）
        ModelCircuitBreaker cb = breaker(
                "rag.model.route.breaker.failure-threshold", "3",
                "rag.model.route.breaker.window-size", "50",
                "rag.model.route.breaker.failure-rate-threshold", "1.0");
        cb.onFailure(SA, "m1", "e1");
        cb.onFailure(SA, "m1", "e2");
        cb.onSuccess(SA, "m1");
        cb.onFailure(SA, "m1", "e3");
        cb.onFailure(SA, "m1", "e4");
        assertEquals(ModelCircuitBreaker.State.CLOSED, cb.state(SA, "m1"), "成功清零后重新计数");
    }

    @Test
    void engineIsolation_sameModelIndependentState() {
        ModelCircuitBreaker cb = breaker("rag.model.route.breaker.failure-threshold", "2");
        cb.onFailure(SA, "qwen", "boom");
        cb.onFailure(SA, "qwen", "boom");
        assertEquals(ModelCircuitBreaker.State.OPEN, cb.state(SA, "qwen"));
        assertEquals(ModelCircuitBreaker.State.CLOSED, cb.state(SB, "qwen"),
                "门禁②：同一模型在两套引擎独立熔断");
        assertTrue(cb.allowRequest(SB, "qwen"));
    }

    @Test
    void halfOpenAfterOpenWindow_thenCloseOnEnoughProbes() throws Exception {
        ModelCircuitBreaker cb = breaker(
                "rag.model.route.breaker.failure-threshold", "2",
                "rag.model.route.breaker.open-seconds", "1",
                "rag.model.route.breaker.half-open-probes", "2");
        cb.onFailure(SA, "m1", "e1");
        cb.onFailure(SA, "m1", "e2");
        assertFalse(cb.allowRequest(SA, "m1"));
        Thread.sleep(1100L);
        assertTrue(cb.allowRequest(SA, "m1"), "到期后半开放行探测");
        assertEquals(ModelCircuitBreaker.State.HALF_OPEN, cb.state(SA, "m1"));
        cb.onSuccess(SA, "m1");
        assertEquals(ModelCircuitBreaker.State.HALF_OPEN, cb.state(SA, "m1"), "探测次数不足仍半开");
        cb.onSuccess(SA, "m1");
        assertEquals(ModelCircuitBreaker.State.CLOSED, cb.state(SA, "m1"), "探测成功达标自动恢复");
    }

    @Test
    void halfOpenFailureReopensImmediately() throws Exception {
        ModelCircuitBreaker cb = breaker(
                "rag.model.route.breaker.failure-threshold", "2",
                "rag.model.route.breaker.open-seconds", "1");
        cb.onFailure(SA, "m1", "e1");
        cb.onFailure(SA, "m1", "e2");
        Thread.sleep(1100L);
        assertTrue(cb.allowRequest(SA, "m1"));
        cb.onFailure(SA, "m1", "probe failed");
        assertEquals(ModelCircuitBreaker.State.OPEN, cb.state(SA, "m1"));
    }

    @Test
    void windowFailureRateAlsoOpens() {
        ModelCircuitBreaker cb = breaker(
                "rag.model.route.breaker.failure-threshold", "100",
                "rag.model.route.breaker.window-size", "4",
                "rag.model.route.breaker.failure-rate-threshold", "0.5");
        cb.onFailure(SA, "m1", "e1");
        cb.onFailure(SA, "m1", "e2");
        assertEquals(ModelCircuitBreaker.State.OPEN, cb.state(SA, "m1"), "窗口失败率 100% ≥ 50% 触发熔断");
    }

    @Test
    void snapshotExposesStateForOpsApi() {
        ModelCircuitBreaker cb = breaker("rag.model.route.breaker.failure-threshold", "1");
        cb.onFailure(SA, "m1", "boom");
        assertEquals("OPEN", cb.snapshot(SA, "m1").get("state"));
        assertEquals("boom", cb.snapshot(SA, "m1").get("lastError"));
    }
}