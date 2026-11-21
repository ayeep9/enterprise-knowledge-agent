package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ToolRateLimiter 单测：60s 滑动窗口、按用户分桶、阈值优先级（P11 门禁④）。
 */
class ToolRateLimiterTest {

    @Test
    void limitsPerUserWithinSlidingWindowAndRecovers() {
        AtomicLong now = new AtomicLong(1_000L);
        ToolRateLimiter limiter = new ToolRateLimiter(now::get);
        ToolProperties properties = new ToolProperties();
        ToolDescriptor descriptor = descriptor(); // 注解限流 2 次/分钟

        assertThat(limiter.tryAcquire(descriptor, "alice", properties)).isTrue();
        assertThat(limiter.tryAcquire(descriptor, "alice", properties)).isTrue();
        assertThat(limiter.tryAcquire(descriptor, "alice", properties)).isFalse();
        assertThat(limiter.used(descriptor, "alice", properties)).isEqualTo(2);
        // 其他用户独立计数
        assertThat(limiter.tryAcquire(descriptor, "bob", properties)).isTrue();

        now.addAndGet(ToolRateLimiter.WINDOW_MS);
        assertThat(limiter.tryAcquire(descriptor, "alice", properties)).isTrue();
    }

    @Test
    void nacosOverrideTakesPrecedenceOverAnnotation() {
        ToolRateLimiter limiter = new ToolRateLimiter(() -> 5_000L);
        ToolProperties properties = new ToolProperties();
        ToolProperties.ToolConfig config = new ToolProperties.ToolConfig();
        config.setRateLimitPerMinute(1);
        properties.getTools().put("rateDemo", config);
        ToolDescriptor descriptor = descriptor();

        assertThat(limiter.tryAcquire(descriptor, "alice", properties)).isTrue();
        assertThat(limiter.tryAcquire(descriptor, "alice", properties)).isFalse();
        assertThat(limiter.limitOf(descriptor, properties)).isEqualTo(1);
    }

    @Test
    void nonPositiveLimitMeansUnlimited() {
        ToolRateLimiter limiter = new ToolRateLimiter(() -> 6_000L);
        ToolProperties properties = new ToolProperties();
        ToolProperties.ToolConfig config = new ToolProperties.ToolConfig();
        config.setRateLimitPerMinute(0);
        properties.getTools().put("rateDemo", config);

        for (int i = 0; i < 100; i++) {
            assertThat(limiter.tryAcquire(descriptor(), "alice", properties)).isTrue();
        }
    }

    @Test
    void windowKeyCanBeSharedAcrossTools() {
        ToolRateLimiter limiter = new ToolRateLimiter(() -> 7_000L);
        ToolProperties properties = new ToolProperties();
        properties.getRateLimit().setPerUser(false);
        ToolProperties.ToolConfig config = new ToolProperties.ToolConfig();
        config.setRateLimitPerMinute(1);
        properties.getTools().put("rateDemo", config);

        assertThat(limiter.tryAcquire(descriptor(), "alice", properties)).isTrue();
        assertThat(limiter.tryAcquire(descriptor(), "bob", properties)).isFalse();
    }

    @Test
    void exceptionCarriesRetryableFlag() {
        ToolExecutionException ex = new ToolExecutionException("rateDemo",
                ToolErrorType.RATE_LIMITED, "调用过于频繁");
        assertThat(ex.toJson()).contains("\"type\":\"RATE_LIMITED\"").contains("\"retryable\":true");
    }

    private ToolDescriptor descriptor() {
        try {
            java.lang.reflect.Method method = SampleTools.class.getMethod("call", String.class);
            return ToolDescriptor.of(new SampleTools(), SampleTools.class, method,
                    method.getAnnotation(Tool.class), method.getAnnotation(RagTool.class), "sampleTools");
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 测试用工具。 */
    static class SampleTools {

        @Tool("限流示例")
        @RagTool(name = "rateDemo", rateLimitPerMinute = 2)
        public String call(@P("值") String value) {
            return value;
        }
    }
}
