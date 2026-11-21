package com.rag.agent.toolkit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 会话记忆配置 SessionProperties（P13，前缀 ai.agent.toolkit.session）
 * ----------------------------------------------------------------------------
 * 全部键由 Nacos 托管、支持热刷新（ConfigurationPropertiesRebinder 就地重绑定）：
 *   - enabled：会话持久化总开关；false = 不落库，Agent 使用内存临时 ChatMemory；
 *   - auto-compress：自动记忆压缩开关；
 *   - ttl-seconds：会话 TTL（秒），写入时顺延（滑动过期）；
 *   - max-message-count：单会话加载上限，超限只取最近 N 条（压缩失败时的截断兜底）；
 *   - compress-threshold：未压缩消息字符总数超过该值触发压缩；
 *   - keep-recent-messages：压缩时保留的最近消息条数（其余折叠为摘要）；
 *   - summary-max-chars：摘要最大字符数（写入 Prompt 约束）；
 *   - cleanup-enabled / cleanup-fixed-delay-ms：TTL 淘汰定时任务开关与周期；
 *   - async-write：消息落库异步化（复用 approvalExecutor，失败仅告警）；
 *   - max-page-size：分页查询单页上限；
 *   - chat-enabled：示例会话问答接口开关。
 *
 * 压缩是可选增强：压缩失败只告警不阻断主对话（降级为不压缩 + 截断）。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "ai.agent.toolkit.session")
public class SessionProperties {

    /** 会话持久化总开关：false = 完全内存会话，不写库。 */
    private boolean enabled = true;

    /** 自动记忆压缩：false = 永不压缩（仅按 max-message-count 截断）。 */
    private boolean autoCompress = true;

    /** 会话 TTL（秒）：每次追加消息顺延；<=0 表示永不过期。 */
    private long ttlSeconds = 604800L;

    /** 单会话加载/保留的消息上限。 */
    private int maxMessageCount = 50;

    /** 触发压缩的未压缩消息字符总数阈值。 */
    private int compressThreshold = 3000;

    /** 压缩时保留的最近消息条数。 */
    private int keepRecentMessages = 6;

    /** 摘要最大字符数。 */
    private int summaryMaxChars = 800;

    /**
     * 压缩调用超时（毫秒）：模型不可用时 Spring AI 默认重试退避可达数分钟，
     * 压缩必须快速失败降级，不能阻塞主对话（门禁③）。<=0 表示不限时。
     */
    private int compressTimeoutMs = 8000;

    /** TTL 淘汰定时任务开关。 */
    private boolean cleanupEnabled = true;

    /** 淘汰任务执行周期（毫秒）。 */
    private long cleanupFixedDelayMs = 60000L;

    /** 消息落库异步化。 */
    private boolean asyncWrite = true;

    /** 分页查询单页上限。 */
    private int maxPageSize = 100;

    /** 示例会话问答接口开关（/internal/session/chat）。 */
    private boolean chatEnabled = true;

    /**
     * TTL 毫秒数。
     *
     * @return 毫秒；<=0 表示不过期
     */
    public long ttlMillis() {
        return ttlSeconds <= 0 ? 0L : ttlSeconds * 1000L;
    }

    /**
     * 计算过期时间。
     *
     * @param base 基准时间（通常为最后活跃时间）
     * @return 过期时间；ttl<=0 返回 null（永不过期）
     */
    public java.time.LocalDateTime expireAt(java.time.LocalDateTime base) {
        return ttlSeconds <= 0 ? null : base.plusSeconds(ttlSeconds);
    }

    /** 压缩保留条数（至少 1）。 */
    public int clampedKeepRecent() {
        return Math.max(1, keepRecentMessages);
    }

    /** 压缩阈值（至少 200 字符，避免误触发）。 */
    public int clampedThreshold() {
        return Math.max(200, compressThreshold);
    }

    /** 加载上限（至少 2 条）。 */
    public int clampedMaxMessages() {
        return Math.max(2, maxMessageCount);
    }

    /** 压缩超时（毫秒，>=0；0 = 不限时）。 */
    public int clampedCompressTimeout() {
        return Math.max(0, compressTimeoutMs);
    }

    /** 单页上限（至少 1）。 */
    public int clampedPageSize() {
        return Math.max(1, maxPageSize);
    }
}