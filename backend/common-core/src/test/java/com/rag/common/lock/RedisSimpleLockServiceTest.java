package com.rag.common.lock;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P3 RedisSimpleLockService 单测（mock StringRedisTemplate，不依赖真实 Redis）。
 * 覆盖：加锁成功/失败、持有者 token、Lua 解锁、Redis 异常降级、runWithLock 语义。
 */
class RedisSimpleLockServiceTest {

    @Test
    void tryLock_success_returnsOwnerToken() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(eq("rag:lock:t:1"), anyString(), eq(Duration.ofSeconds(10))))
                .thenReturn(true);

        RedisSimpleLockService lock = new RedisSimpleLockService(redis);
        String owner = lock.tryLock("rag:lock:t:1", Duration.ofSeconds(10));
        assertNotNull(owner);
        assertFalse(owner.isBlank());
    }

    @Test
    void tryLock_fail_returnsNull_whenKeyHeld() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);

        RedisSimpleLockService lock = new RedisSimpleLockService(redis);
        assertNull(lock.tryLock("rag:lock:t:1", Duration.ofSeconds(10)));
    }

    @Test
    void tryLock_redisDown_returnsNull_graceful() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new RuntimeException("Connection refused"));
        RedisSimpleLockService lock = new RedisSimpleLockService(redis);
        // 降级：不抛异常，返回 null
        assertNull(lock.tryLock("rag:lock:t:1", Duration.ofSeconds(10)));
    }

    @Test
    void unlock_runsLuaWithOwner() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisSimpleLockService lock = new RedisSimpleLockService(redis);
        lock.unlock("rag:lock:t:1", "owner-xyz");
        verify(redis).execute(any(DefaultRedisScript.class),
                eq(java.util.List.of("rag:lock:t:1")), eq("owner-xyz"));
    }

    @Test
    void runWithLock_executesOnlyWhenAcquired() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        // 第一次拿到，第二次拿不到（模拟并发争抢）
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenReturn(true).thenReturn(false);
        RedisSimpleLockService lock = new RedisSimpleLockService(redis);

        AtomicInteger ran = new AtomicInteger();
        assertTrue(lock.runWithLock("k", Duration.ofSeconds(5), ran::incrementAndGet));
        assertEquals(1, ran.get());
        assertFalse(lock.runWithLock("k", Duration.ofSeconds(5), ran::incrementAndGet));
        assertEquals(1, ran.get()); // 第二次没执行
    }
}
