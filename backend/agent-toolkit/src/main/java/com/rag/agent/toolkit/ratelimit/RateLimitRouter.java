package com.rag.agent.toolkit.ratelimit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.invoke.ToolRateLimiter;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * ============================================================================
 * 限流门面 RateLimitRouter（P12）
 * ----------------------------------------------------------------------------
 * 选择顺序（每次调用实时判定，支持 Nacos 热刷新，无需重启）：
 *   1. ai.agent.toolkit.rate-limit.distributed.enabled=false → 强制单机滑动窗口；
 *   2. Redis Bean 缺失 → 单机；
 *   3. Redis 调用抛异常（连接失败/超时/脚本错误）→ 捕获并降级单机，
 *      打印 WARN「Redis 分布式限流不可用，自动降级单机滑动窗口」，工具调用继续；
 *   4. 正常 → Redis 分布式滑动窗口（多 gateway 实例共享计数）。
 *
 * 降级只影响限流实现，不改变阈值语义与 RATE_LIMITED 错误码；
 * 降级计数/最近错误通过 status() 暴露给 /internal/tool-audit/status 排障。
 * ============================================================================
 */
public class RateLimitRouter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitRouter.class);

    private final ToolRateLimiter memory;

    private final Supplier<RedisSlidingWindowRateLimiter> redisSupplier;

    private final ToolProperties properties;

    private final AtomicLong redisHits = new AtomicLong();

    private final AtomicLong fallbackCount = new AtomicLong();

    private final AtomicLong lastFallbackAt = new AtomicLong();

    private volatile String lastError;

    private volatile String mode = "memory";

    /**
     * 生产构造器（Spring ObjectProvider 延迟取 Bean，避免循环依赖）。
     *
     * @param memory     单机限流
     * @param redis      Redis 限流（可空）
     * @param properties 配置
     */
    public RateLimitRouter(ToolRateLimiter memory,
                           ObjectProvider<RedisSlidingWindowRateLimiter> redis,
                           ToolProperties properties) {
        this(memory, redis::getIfAvailable, properties);
    }

    /**
     * 测试构造器。
     *
     * @param memory     单机限流
     * @param redis      Redis 限流提供者（可返回 null）
     * @param properties 配置
     */
    public RateLimitRouter(ToolRateLimiter memory,
                           Supplier<RedisSlidingWindowRateLimiter> redis,
                           ToolProperties properties) {
        this.memory = memory;
        this.redisSupplier = redis;
        this.properties = properties;
    }

    @Override
    public boolean tryAcquire(ToolDescriptor descriptor, String user, ToolProperties props) {
        if (!properties.getRateLimit().getDistributed().isEnabled()) {
            mode = "memory(disabled)";
            return memory.tryAcquire(descriptor, user, props);
        }
        RedisSlidingWindowRateLimiter redis = redisSupplier.get();
        if (redis == null) {
            mode = "memory(no-redis)";
            return memory.tryAcquire(descriptor, user, props);
        }
        try {
            boolean allowed = redis.tryAcquire(descriptor, user, props);
            redisHits.incrementAndGet();
            mode = "redis";
            return allowed;
        } catch (RuntimeException ex) {
            degrade(descriptor, user, ex);
            return memory.tryAcquire(descriptor, user, props);
        }
    }

    @Override
    public int used(ToolDescriptor descriptor, String user, ToolProperties props) {
        if (!properties.getRateLimit().getDistributed().isEnabled()) {
            return memory.used(descriptor, user, props);
        }
        RedisSlidingWindowRateLimiter redis = redisSupplier.get();
        if (redis == null) {
            return memory.used(descriptor, user, props);
        }
        try {
            return redis.used(descriptor, user, props);
        } catch (RuntimeException ex) {
            degrade(descriptor, user, ex);
            return memory.used(descriptor, user, props);
        }
    }

    @Override
    public int limitOf(ToolDescriptor descriptor, ToolProperties props) {
        return memory.limitOf(descriptor, props);
    }

    @Override
    public String mode() {
        return mode;
    }

    /**
     * 限流运行态快照（/internal/tool-audit/status 用）。
     *
     * @return 状态 Map
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("distributedEnabled", properties.getRateLimit().getDistributed().isEnabled());
        map.put("keyPrefix", properties.getRateLimit().getDistributed().getKeyPrefix());
        map.put("perUser", properties.getRateLimit().isPerUser());
        map.put("mode", mode);
        map.put("redisHits", redisHits.get());
        map.put("fallbackCount", fallbackCount.get());
        long at = lastFallbackAt.get();
        map.put("lastFallbackAt", at == 0 ? null : Instant.ofEpochMilli(at).toString());
        map.put("lastError", lastError);
        return map;
    }

    /**
     * 降级到单机实现并记录（不抛出，保证调用链不中断）。
     *
     * @param descriptor 工具
     * @param user       用户
     * @param ex         Redis 异常
     */
    private void degrade(ToolDescriptor descriptor, String user, RuntimeException ex) {
        fallbackCount.incrementAndGet();
        lastFallbackAt.set(System.currentTimeMillis());
        lastError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        mode = "memory(fallback)";
        log.warn("[RateLimit] Redis 分布式限流不可用，自动降级单机滑动窗口（工具调用不中断）"
                        + " tool={} user={} err={}: {}",
                descriptor.name(), user, ex.getClass().getSimpleName(), ex.getMessage());
    }
}
