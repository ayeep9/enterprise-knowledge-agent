package com.rag.kb.pipeline;

import com.rag.kb.config.ImportProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P17 重试退避策略单测（门禁②：次数 + 指数退避 + 封顶）。
 */
class ImportRetryPolicyTest {

    private ImportProperties props(int maxRetry, long backoff, long maxBackoff) {
        ImportProperties p = new ImportProperties();
        p.setMaxRetry(maxRetry);
        p.setRetryBackoffMs(backoff);
        p.setMaxBackoffMs(maxBackoff);
        return p;
    }

    @Test
    @DisplayName("退避按 2 的幂递增：3s → 6s → 12s")
    void backoffDoubles() {
        ImportRetryPolicy policy = new ImportRetryPolicy(props(4, 3000, 60000));
        assertEquals(3000, policy.backoffMillis(1));
        assertEquals(6000, policy.backoffMillis(2));
        assertEquals(12000, policy.backoffMillis(3));
    }

    @Test
    @DisplayName("退避封顶 maxBackoffMs")
    void backoffCapped() {
        ImportRetryPolicy policy = new ImportRetryPolicy(props(6, 3000, 5000));
        assertEquals(5000, policy.backoffMillis(3));
        assertEquals(5000, policy.backoffMillis(10));
    }

    @Test
    @DisplayName("maxRetry=总尝试次数：3 表示首次 + 2 次重试")
    void canRetryRespectsMaxAttempts() {
        ImportRetryPolicy policy = new ImportRetryPolicy(props(3, 3000, 60000));
        assertTrue(policy.canRetry(0));
        assertTrue(policy.canRetry(1));
        assertFalse(policy.canRetry(2), "第 3 次尝试（attempt=2）失败后不再重试");
    }

    @Test
    @DisplayName("maxRetry=1 时一次都不重试")
    void noRetryWhenMaxAttemptsOne() {
        ImportRetryPolicy policy = new ImportRetryPolicy(props(1, 3000, 60000));
        assertFalse(policy.canRetry(0));
    }

    @Test
    @DisplayName("非法退避配置（0/负）退化为 1ms，不会死循环")
    void illegalBackoffFallsBackToOneMs() {
        ImportRetryPolicy policy = new ImportRetryPolicy(props(3, 0, 0));
        assertEquals(1, policy.backoffMillis(1));
        assertEquals(1, policy.backoffMillis(2));
    }
}
