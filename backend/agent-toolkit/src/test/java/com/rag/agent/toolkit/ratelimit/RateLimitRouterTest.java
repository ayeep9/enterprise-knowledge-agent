package com.rag.agent.toolkit.ratelimit;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.invoke.ToolRateLimiter;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.lang.reflect.Method;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RateLimitRouter 单测（P12 门禁②）：开关 / Bean 缺失 / Redis 异常三条降级路径，
 * 以及正常路径走 Redis、降级后工具调用不中断（仍返回单机判定结果）。
 */
@ExtendWith(MockitoExtension.class)
class RateLimitRouterTest {

    @Mock
    private ToolRateLimiter memory;

    @Mock
    private RedisSlidingWindowRateLimiter redis;

    private ToolProperties properties;

    private ToolDescriptor descriptor;

    @BeforeEach
    void setUp() throws Exception {
        properties = new ToolProperties();
        Method method = DemoTool.class.getMethod("echo", String.class);
        descriptor = ToolDescriptor.of(new DemoTool(), DemoTool.class, method,
                method.getAnnotation(Tool.class), method.getAnnotation(RagTool.class), "demoTool");
    }

    @Test
    void distributedDisabledForcesMemoryLimiter() {
        properties.getRateLimit().getDistributed().setEnabled(false);
        when(memory.tryAcquire(any(), any(), any())).thenReturn(true);
        RateLimitRouter router = new RateLimitRouter(memory, () -> redis, properties);

        assertThat(router.tryAcquire(descriptor, "alice", properties)).isTrue();
        assertThat(router.mode()).isEqualTo("memory(disabled)");
        verify(redis, never()).tryAcquire(any(), any(), any());
    }

    @Test
    void missingRedisBeanFallsBackToMemory() {
        when(memory.tryAcquire(any(), any(), any())).thenReturn(true);
        RateLimitRouter router = new RateLimitRouter(memory, () -> null, properties);

        assertThat(router.tryAcquire(descriptor, "alice", properties)).isTrue();
        assertThat(router.mode()).isEqualTo("memory(no-redis)");
    }

    @Test
    void redisPathReturnsRedisDecisionAndCountsHit() {
        when(redis.tryAcquire(any(), any(), any())).thenReturn(false);
        RateLimitRouter router = new RateLimitRouter(memory, () -> redis, properties);

        assertThat(router.tryAcquire(descriptor, "alice", properties)).isFalse();
        assertThat(router.mode()).isEqualTo("redis");
        verify(memory, never()).tryAcquire(any(), any(), any());
        Map<String, Object> status = router.status();
        assertThat(status.get("redisHits")).isEqualTo(1L);
        assertThat(status.get("fallbackCount")).isEqualTo(0L);
        assertThat(status.get("distributedEnabled")).isEqualTo(true);
        assertThat(status.get("keyPrefix")).isEqualTo("agent:tool:ratelimit");
    }

    @Test
    void redisFailureDegradesToMemoryWithoutBreakingCall() {
        when(redis.tryAcquire(any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Unable to connect to Redis"));
        when(memory.tryAcquire(any(), any(), any())).thenReturn(true);
        RateLimitRouter router = new RateLimitRouter(memory, () -> redis, properties);

        assertThat(router.tryAcquire(descriptor, "alice", properties)).isTrue();
        assertThat(router.mode()).isEqualTo("memory(fallback)");

        Map<String, Object> status = router.status();
        assertThat(status.get("fallbackCount")).isEqualTo(1L);
        assertThat(status.get("lastFallbackAt")).isNotNull();
        assertThat(String.valueOf(status.get("lastError"))).contains("Unable to connect to Redis");
    }

    @Test
    void usedDegradesAsWellWhenRedisBroken() {
        when(redis.used(any(), any(), any())).thenThrow(new IllegalStateException("script error"));
        when(memory.used(any(), any(), any())).thenReturn(2);
        RateLimitRouter router = new RateLimitRouter(memory, () -> redis, properties);

        assertThat(router.used(descriptor, "alice", properties)).isEqualTo(2);
        assertThat(router.status().get("fallbackCount")).isEqualTo(1L);
    }

    @Test
    void limitOfAlwaysDelegatesToMemoryImplementation() {
        when(memory.limitOf(any(), any())).thenReturn(5);
        RateLimitRouter router = new RateLimitRouter(memory, () -> redis, properties);

        assertThat(router.limitOf(descriptor, properties)).isEqualTo(5);
    }

    /** 测试用工具。 */
    public static class DemoTool {

        @Tool("演示回显")
        @RagTool(name = "demoEcho", rateLimitPerMinute = 3)
        public String echo(@P("名字") String name) {
            return name;
        }
    }
}
