package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.ratelimit.RateLimiter;
import com.rag.agent.toolkit.registry.ToolDescriptor;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * ============================================================================
 * 工具限流器 ToolRateLimiter（P11）
 * ----------------------------------------------------------------------------
 * 单机滑动窗口（默认 60s）计数，key = 工具限流 key（可按用户分桶）：
 *   - 阈值优先级：Nacos tools.&lt;name&gt;.rate-limit-per-minute &gt;
 *                 @RagTool(rateLimitPerMinute) &gt; 全局默认值；
 *   - 超过阈值抛 RATE_LIMITED（retryable=true），模型收到错误 JSON 后可提示用户稍后重试；
 *   - 内存实现，随进程重启清零；分布式多实例如需全局配额可替换为 Redis 实现（接口不变）。
 *
 * 说明：与 Gateway 入口 Sentinel QPS 限流分层：Sentinel 保护 HTTP 入口，
 *       本限流器保护「单个 Agent 工具」这一更细粒度资源。
 * ============================================================================
 */
public class ToolRateLimiter implements RateLimiter {

    /** 窗口长度（毫秒）。 */
    static final long WINDOW_MS = 60_000L;

    private final Map<String, Deque<Long>> windows = new ConcurrentHashMap<>();

    private final LongSupplier clock;

    /** 生产构造器：系统时钟。 */
    public ToolRateLimiter() {
        this(System::currentTimeMillis);
    }

    /**
     * 测试构造器：可注入时钟。
     *
     * @param clock 毫秒时钟
     */
    public ToolRateLimiter(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * 尝试获取一次调用配额。
     *
     * @param descriptor 工具
     * @param user       当前用户
     * @param properties 配置（热读）
     * @return true = 放行；false = 触发限流
     */
    @Override
    public boolean tryAcquire(ToolDescriptor descriptor, String user, ToolProperties properties) {
        int limit = limitOf(descriptor, properties);
        if (limit <= 0) {
            return true;
        }
        String key = keyOf(descriptor, user, properties);
        long now = clock.getAsLong();
        Deque<Long> window = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && now - window.peekFirst() >= WINDOW_MS) {
                window.pollFirst();
            }
            if (window.size() >= limit) {
                return false;
            }
            window.addLast(now);
            return true;
        }
    }

    /**
     * 当前窗口内已用配额（运维/测试）。
     *
     * @param descriptor 工具
     * @param user       用户
     * @param properties 配置
     * @return 已用次数
     */
    @Override
    public int used(ToolDescriptor descriptor, String user, ToolProperties properties) {
        Deque<Long> window = windows.get(keyOf(descriptor, user, properties));
        if (window == null) {
            return 0;
        }
        synchronized (window) {
            long now = clock.getAsLong();
            window.removeIf(ts -> now - ts >= WINDOW_MS);
            return window.size();
        }
    }

    @Override
    public String mode() {
        return "memory";
    }

    /** 清空全部窗口（测试）。 */
    public void reset() {
        windows.clear();
    }

    /**
     * 解析生效阈值。
     *
     * @param descriptor 工具
     * @param properties 配置
     * @return 每分钟上限（&lt;=0 = 不限流）
     */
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

    /**
     * 构造分桶 key。
     *
     * @param descriptor 工具
     * @param user       用户
     * @param properties 配置
     * @return 限流 key
     */
    private String keyOf(ToolDescriptor descriptor, String user, ToolProperties properties) {
        String tool = descriptor.rateLimitKey().isBlank() ? descriptor.name() : descriptor.rateLimitKey();
        return properties.getRateLimit().isPerUser() ? user + "|" + tool : tool;
    }
}
