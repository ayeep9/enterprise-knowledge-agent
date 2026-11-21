package com.rag.agent.toolkit.ratelimit;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RedisSlidingWindowRateLimiter 单测（P12 门禁①）：Lua 返回值语义、key 结构、
 * 阈值 &lt;=0 放行、per-user=false 全局桶、Redis 异常向门面透出。
 */
@ExtendWith(MockitoExtension.class)
class RedisSlidingWindowRateLimiterTest {

    @Mock
    private StringRedisTemplate redis;

    private ToolProperties properties;

    private RedisSlidingWindowRateLimiter limiter;

    @BeforeEach
    void setUp() {
        properties = new ToolProperties();
        limiter = new RedisSlidingWindowRateLimiter(redis, () -> 1_700_000_000_000L);
    }

    @Test
    void acquireHitsRedisWithContractKeyAndReturnsTrue() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(1L);

        assertThat(limiter.tryAcquire(descriptor("echo"), "alice", properties)).isTrue();

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keys.capture(), eq("1700000000000"),
                eq("60000"), eq("3"), any());
        assertThat(keys.getValue()).containsExactly("agent:tool:ratelimit:demoKey:alice");
    }

    @Test
    void acquireReturnsFalseWhenScriptSaysOverLimit() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(0L);

        assertThat(limiter.tryAcquire(descriptor("echo"), "bob", properties)).isFalse();
    }

    @Test
    void usedReadsCurrentWindowCount() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(7L);

        assertThat(limiter.used(descriptor("echo"), "alice", properties)).isEqualTo(7);
    }

    @Test
    void limitZeroBypassesRedisEntirely() throws Exception {
        properties.getRateLimit().setDefaultPerMinute(0);

        assertThat(limiter.tryAcquire(descriptor("free"), "alice", properties)).isTrue();
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(), any(), any(), any());
    }

    @Test
    void nacoOverrideWinsOverAnnotationThreshold() throws Exception {
        ToolProperties.ToolConfig cfg = new ToolProperties.ToolConfig();
        cfg.setRateLimitPerMinute(9);
        properties.getTools().put("demoEcho", cfg);

        assertThat(limiter.limitOf(descriptor("echo"), properties)).isEqualTo(9);
    }

    @Test
    void perUserDisabledUsesGlobalKey() throws Exception {
        properties.getRateLimit().setPerUser(false);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(1L);

        limiter.tryAcquire(descriptor("echo"), "alice", properties);

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keys.capture(), any(), any(), any(), any());
        assertThat(keys.getValue()).containsExactly("agent:tool:ratelimit:demoKey:global");
    }

    @Test
    void blankUserFallsBackToAnonymousKey() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(1L);

        limiter.tryAcquire(descriptor("echo"), "  ", properties);

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keys.capture(), any(), any(), any(), any());
        assertThat(keys.getValue()).containsExactly("agent:tool:ratelimit:demoKey:anonymous");
    }

    @Test
    void redisFailurePropagatesToRouterForDegrade() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("connection refused"));

        assertThatThrownBy(() -> limiter.tryAcquire(descriptor("echo"), "alice", properties))
                .isInstanceOf(RedisConnectionFailureException.class);
    }

    @Test
    void customKeyPrefixFromConfig() throws Exception {
        properties.getRateLimit().getDistributed().setKeyPrefix("rag:test:rl");
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(1L);

        limiter.tryAcquire(descriptor("echo"), "alice", properties);

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keys.capture(), any(), any(), any(), any());
        assertThat(keys.getValue()).containsExactly("rag:test:rl:demoKey:alice");
    }

    private static ToolDescriptor descriptor(String methodName) throws Exception {
        Method method = DemoTool.class.getMethod(methodName, String.class);
        return ToolDescriptor.of(new DemoTool(), DemoTool.class, method,
                method.getAnnotation(Tool.class), method.getAnnotation(RagTool.class), "demoTool");
    }

    /** 测试用工具（注解即契约）。 */
    public static class DemoTool {

        @Tool("演示回显")
        @RagTool(name = "demoEcho", rateLimitKey = "demoKey", rateLimitPerMinute = 3)
        public String echo(@P("名字") String name) {
            return name;
        }

        @Tool("不限流工具")
        @RagTool(name = "demoFree", rateLimitPerMinute = 0)
        public String free(@P("名字") String name) {
            return name;
        }
    }
}
