package com.rag.common.lock;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * ============================================================================
 * P3 分布式锁抽象（common-core，三服务共用）
 * ----------------------------------------------------------------------------
 * 规范：
 *   - key 统一前缀 rag:lock:{业务域}:{目标}；
 *   - TTL 必须覆盖任务最长执行时间（超时自动释放，防死锁）；
 *   - 释放必须校验持有者（owner token），防误删他人锁；
 *   - 锁不可用/获取失败：调用方按业务语义优雅降级（调度跳过本轮、高危任务绝不重复执行）。
 *
 * 演示实现 redis-simple（{@link RedisSimpleLockService}）；
 * 生产推荐 Redisson（watchdog 续期+可重入），后续切换 impl=redisson 即可。
 */
public interface LockService {

    /**
     * 尝试加锁（SETNX + TTL）。立即返回，不阻塞等待。
     *
     * @param key 锁键（业务方传 rag:lock:{域}:{目标}）
     * @param ttl 锁持有时间，必须覆盖任务最长执行时间
     * @return 成功返回 owner token（解锁时必须原样传回）；失败返回 null
     */
    String tryLock(String key, Duration ttl);

    /**
     * 释放锁（Lua 原子校验 owner，只删自己的锁）。
     *
     * @param key   锁键
     * @param owner tryLock 返回的 owner token
     */
    void unlock(String key, String owner);

    /**
     * 模板方法：尝试加锁 → 执行动作 → finally 释放；拿不到锁则不执行。
     *
     * @param key    锁键
     * @param ttl    TTL
     * @param action 临界区动作
     * @return true=拿到锁且执行了；false=没拿到锁（或锁被关闭，由实现决定是否仍执行）
     */
    boolean runWithLock(String key, Duration ttl, Runnable action);

    /**
     * 带返回值的模板方法。拿不到锁时返回 fallback 结果。
     */
    <T> T callWithLock(String key, Duration ttl, Supplier<T> action, Supplier<T> onLockFail);
}
