package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P10 门禁⑤：熔断状态机（阈值打开 / 冷却半开 / 成功复位）。
 */
class BridgeCircuitBreakerTest {

    private BridgeProperties properties(int threshold, int cooldown) {
        BridgeProperties properties = new BridgeProperties();
        properties.getFallback().setFailureThreshold(threshold);
        properties.getFallback().setCooldownSeconds(cooldown);
        return properties;
    }

    @Test
    void opensAfterThresholdAndClosesOnSuccess() {
        BridgeCircuitBreaker breaker = new BridgeCircuitBreaker(properties(2, 60));
        breaker.recordFailure(new IllegalStateException("1"));
        assertFalse(breaker.isOpenRaw());
        assertEquals(1, breaker.consecutiveFailures());

        breaker.recordFailure(new IllegalStateException("2"));
        assertTrue(breaker.isOpenRaw());
        assertTrue(breaker.isOpen());

        breaker.recordSuccess();
        assertFalse(breaker.isOpenRaw());
        assertEquals(0, breaker.consecutiveFailures());
    }

    @Test
    void cooldownAllowsHalfOpenProbe() throws Exception {
        BridgeCircuitBreaker breaker = new BridgeCircuitBreaker(properties(1, 1));
        breaker.recordFailure(new IllegalStateException("boom"));
        assertTrue(breaker.isOpen());

        Thread.sleep(1100L);
        assertFalse(breaker.isOpen());
        assertTrue(breaker.isOpenRaw());
    }

    @Test
    void resetClearsState() {
        BridgeCircuitBreaker breaker = new BridgeCircuitBreaker(properties(1, 60));
        breaker.recordFailure(new IllegalStateException("boom"));
        assertTrue(breaker.isOpenRaw());
        breaker.reset();
        assertFalse(breaker.isOpenRaw());
        assertEquals(0, breaker.consecutiveFailures());
    }
}
