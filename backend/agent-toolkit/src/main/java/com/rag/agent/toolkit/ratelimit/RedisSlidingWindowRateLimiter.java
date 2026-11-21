package com.rag.agent.toolkit.ratelimit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * ============================================================================
 * Redis 分布式滑动窗口限流 RedisSlidingWindowRateLimiter（P12）
 * ----------------------------------------------------------------------------
 * 设计要点：
 *   1. key 结构固定为 {@code agent:tool:ratelimit:{toolName}:{authId}}
 *      （authId = 用户 ID；per-user=false 时为 global；用户缺失为 anonymous）；
 *   2. 单条 Lua 脚本完成「清理过期成员 → 计数 → 未超限则写入」，
 *      Redis 单线程执行保证「判断 + 写入」原子，避免多实例并发超卖；
 *   3. 成员用 UUID，score 取毫秒时间戳，PEXPIRE 兜底防冷 key 常驻；
 *   4. 阈值 &lt;=0 视为不限流（与单机实现一致）；
 *   5. Redis 异常不在此捕获——由 {@link RateLimitRouter} 统一降级到单机限流，
 *      保证工具调用链路不因缓存故障中断（门禁②）。
 * ============================================================================
 */
public class RedisSlidingWindowRateLimiter implements RateLimiter {

    /** 单个 key 的默认前缀（可由 ai.agent.toolkit.rate-limit.distributed.key-prefix 覆盖）。 */
    public static final String DEFAULT_KEY_PREFIX = "agent:tool:ratelimit";

    /** 原子获取配额：清理窗口 → 计数 → 未超限写入。 */
    private static final String ACQUIRE_LUA = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local member = ARGV[4]
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
            local count = redis.call('ZCARD', key)
            if count >= limit then
                return 0
            end
            redis.call('ZADD', key, now, member)
            redis.call('PEXPIRE', key, window)
            return 1
            """;

    /** 只读计数：清理窗口 → 返回当前成员数。 */
    private static final String COUNT_LUA = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
            return redis.call('ZCARD', key)
            """;

    private static final DefaultRedisScript<Long> ACQUIRE_SCRIPT =
            new DefaultRedisScript<>(ACQUIRE_LUA, Long.class);

    private static final DefaultRedisScript<Long> COUNT_SCRIPT =
            new DefaultRedisScript<>(COUNT_LUA, Long.class);

    private final StringRedisTemplate redis;

    private final LongSupplier clock;

    /**
     * 生产构造器：系统时钟。
     *
     * @param redis StringRedisTemplate（项目已有连接工厂，不新增客户端）
     */
    public RedisSlidingWindowRateLimiter(StringRedisTemplate redis) {
        this(redis, System::currentTimeMillis);
    }

    /**
     * 测试构造器：可注入时钟。
     *
     * @param redis Redis 模板
     * @param clock 毫秒时钟
     */
    public RedisSlidingWindowRateLimiter(StringRedisTemplate redis, LongSupplier clock) {
        this.redis = redis;
        this.clock = clock;
    }

    @Override
    public boolean tryAcquire(ToolDescriptor descriptor, String user, ToolProperties properties) {
        int limit = limitOf(descriptor, properties);
        if (limit <= 0) {
            return true;
        }
        // 注意：RedisTemplate.execute 是可变参数（Object...），不能直接传 List，否则整表会变成一个 ARGV
        Long result = redis.execute(ACQUIRE_SCRIPT, List.of(keyOf(descriptor, user, properties)),
                String.valueOf(clock.getAsLong()), String.valueOf(WINDOW_MS),
                String.valueOf(limit), UUID.randomUUID().toString());
        return result != null && result > 0;
    }

    @Override
    public int used(ToolDescriptor descriptor, String user, ToolProperties properties) {
        Long count = redis.execute(COUNT_SCRIPT, List.of(keyOf(descriptor, user, properties)),
                String.valueOf(clock.getAsLong()), String.valueOf(WINDOW_MS));
        return count == null ? 0 : count.intValue();
    }

    @Override
    public int limitOf(ToolDescriptor descriptor, ToolProperties properties) {
        Integer override = properties.rateLimitOverride(descriptor.name());
        if (override != null) {
            return override;
        }
        if (descriptor.rateLimitPerMinute() > 0) {
            return descriptor.rateLimitPerMinute();
        }
        return properties.getRateLimit().getDefaultPerMinute();
    }

    @Override
    public String mode() {
        return "redis";
    }

    /**
     * 构造限流 key（契约：agent:tool:ratelimit:{toolName}:{authId}）。
     *
     * @param descriptor 工具
     * @param user       用户（可空）
     * @param properties 配置
     * @return Redis key
     */
    public String keyOf(ToolDescriptor descriptor, String user, ToolProperties properties) {
        String prefix = properties.getRateLimit().getDistributed().getKeyPrefix();
        if (prefix == null || prefix.isBlank()) {
            prefix = DEFAULT_KEY_PREFIX;
        }
        String tool = descriptor.rateLimitKey().isBlank() ? descriptor.name() : descriptor.rateLimitKey();
        String authId;
        if (!properties.getRateLimit().isPerUser()) {
            authId = "global";
        } else {
            authId = (user == null || user.isBlank()) ? "anonymous" : user;
        }
        return prefix + ":" + tool + ":" + authId;
    }
}
