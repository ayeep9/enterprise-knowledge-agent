package com.rag.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * P3 分布式锁配置 rag.lock.*（三服务共用，位于 common-core）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：
 *   - impl=redis-simple：基于 SETNX+TTL+Lua 持有者校验，复用 StringRedisTemplate，零新依赖；
 *   - enabled=true 即开启，单实例行为与不加锁一致（只多一次 Redis SET/DEL）。
 * 生产推荐写法（Prod）：
 *   - 切换 impl=redisson（RedissonClient，自带 watchdog 续期、可重入、集群哨兵支持），
 *     本类保留 redisson 占位，接入时在 RedissonLockService 实现即可；
 *   - TTL 必须覆盖任务最长执行时间（超时自动释放防死锁）。
 */
@Data
@ConfigurationProperties(prefix = "rag.lock")
public class LockProperties {

    /** 锁实现：redis-simple（演示默认）| redisson（生产推荐，待接入）。 */
    private String impl = "redis-simple";

    /** 是否启用分布式锁（关闭则 LockService 降级为本地 no-op，单实例行为不变）。 */
    private boolean enabled = true;

    /** 默认锁 TTL（秒）：必须 >= 任务最长执行时间，超时自动释放防死锁。 */
    private long defaultTtlSeconds = 120;
}
