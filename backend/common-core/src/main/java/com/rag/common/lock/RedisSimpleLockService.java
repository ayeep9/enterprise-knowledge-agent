package com.rag.common.lock;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * ============================================================================
 * P3 redis-simple 分布式锁实现（演示默认）
 * ----------------------------------------------------------------------------
 * 原理：
 *   - 加锁：SET key owner NX PX ttl（原子，SETNX+过期一步到位，避免二者非原子导致的死锁）；
 *   - 解锁：Lua 脚本「GET==owner 才 DEL」原子校验持有者，防误删他人锁；
 *   - owner=UUID，每把锁唯一标识。
 *
 * 与生产 Redisson 的差异（注释）：
 *   - 无 watchdog 自动续期：长任务必须把 TTL 设够大（覆盖最长执行时间）；
 *   - 不可重入：同一线程不要嵌套拿同一把锁；
 *   - 生产建议切 Redisson（impl=redisson），获得续期/可重入/集群支持。
 *
 * 降级纪律：Redis 不可达时 tryLock 捕获异常返回 null（调用方按业务降级），
 *   不把 Redis 故障放大为服务不可用。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "rag.lock.impl", havingValue = "redis-simple", matchIfMissing = true)
public class RedisSimpleLockService implements LockService {

    /** 解锁 Lua：仅当 value==owner 才 DEL（原子，防误删）。 */
    private static final String UNLOCK_LUA =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";

    private final StringRedisTemplate redis;

    @Autowired
    public RedisSimpleLockService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public String tryLock(String key, Duration ttl) {
        String owner = UUID.randomUUID().toString();
        try {
            // NX=key 不存在才成功；PX=毫秒过期（TTL 覆盖任务最长时间，超时自动释放）
            Boolean ok = redis.opsForValue()
                    .setIfAbsent(key, owner, ttl);
            if (Boolean.TRUE.equals(ok)) {
                return owner;
            }
            return null;
        } catch (Exception e) {
            // Redis 不可达：降级为拿不到锁（调用方跳过本轮，不放大故障）
            log.warn("[RedisSimpleLock] 加锁异常 key={}, 降级为拿不到锁: {}", key, e.getMessage());
            return null;
        }
    }

    @Override
    public void unlock(String key, String owner) {
        if (owner == null) return;
        try {
            DefaultRedisScript<Long> script = new DefaultRedisScript<>(UNLOCK_LUA, Long.class);
            redis.execute(script, List.of(key), owner);
        } catch (Exception e) {
            // 解锁失败不影响正确性（锁会按 TTL 自动过期），仅记日志
            log.warn("[RedisSimpleLock] 解锁异常 key={}: {}", key, e.getMessage());
        }
    }

    @Override
    public boolean runWithLock(String key, Duration ttl, Runnable action) {
        String owner = tryLock(key, ttl);
        if (owner == null) {
            log.info("[RedisSimpleLock] 未拿到锁，跳过 key={}", key);
            return false;
        }
        try {
            action.run();
            return true;
        } finally {
            unlock(key, owner);
        }
    }

    @Override
    public <T> T callWithLock(String key, Duration ttl, Supplier<T> action, Supplier<T> onLockFail) {
        String owner = tryLock(key, ttl);
        if (owner == null) {
            return onLockFail.get();
        }
        try {
            return action.get();
        } finally {
            unlock(key, owner);
        }
    }
}
