package com.rag.agent.toolkit.ratelimit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.registry.ToolDescriptor;

/**
 * ============================================================================
 * 工具限流统一门面 RateLimiter（P12）
 * ----------------------------------------------------------------------------
 * P11 的 {@code ToolRateLimiter}（单机滑动窗口）与 P12 新增的
 * {@code RedisSlidingWindowRateLimiter}（分布式滑动窗口）实现同一契约，
 * 由 {@link RateLimitRouter} 按 Nacos 开关与 Redis 健康状态选择实现。
 *
 * 阈值语义统一：Nacos tools.&lt;name&gt;.rate-limit-per-minute &gt;
 *   @RagTool(rateLimitPerMinute) &gt; 全局默认值（&lt;=0 表示不限流）。
 * ============================================================================
 */
public interface RateLimiter {

    /** 窗口长度（毫秒）：1 分钟固定滚动窗口。 */
    long WINDOW_MS = 60_000L;

    /**
     * 尝试获取一次调用配额。
     *
     * @param descriptor 工具
     * @param user       当前用户（可空）
     * @param properties 配置（热读）
     * @return true = 放行；false = 触发限流
     */
    boolean tryAcquire(ToolDescriptor descriptor, String user, ToolProperties properties);

    /**
     * 当前窗口内已用配额（运维/测试）。
     *
     * @param descriptor 工具
     * @param user       用户
     * @param properties 配置
     * @return 已用次数
     */
    int used(ToolDescriptor descriptor, String user, ToolProperties properties);

    /**
     * 解析生效阈值。
     *
     * @param descriptor 工具
     * @param properties 配置
     * @return 每分钟上限（&lt;=0 = 不限流）
     */
    int limitOf(ToolDescriptor descriptor, ToolProperties properties);

    /**
     * 当前实现标识（排障/状态接口）。
     *
     * @return redis / memory / memory(disabled) 等
     */
    String mode();
}
