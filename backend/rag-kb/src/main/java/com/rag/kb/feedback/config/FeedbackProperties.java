package com.rag.kb.feedback.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 反馈配置 FeedbackProperties（P24，前缀 rag.retrieval.feedback）
 * ----------------------------------------------------------------------------
 * 全部键支持 Nacos 下发热刷新（ConfigurationPropertiesRebinder 就地重绑）：
 *   enabled                    反馈总开关（false=提交 503，存量可读）
 *   reflow-enabled             回流开关（false=只收集反馈，不进评估池）
 *   dedupe-window-seconds      同 kbId+query 去重窗口（默认 300s）
 *   daily-reflow-limit-per-kb  单空间每日回流上限（超出后告警不再新增）
 *   queue-size                 异步回流队列容量（满则丢弃，绝不阻塞问答）
 *   max-retries                落库失败重试次数（默认 3）
 *   retry-backoff-ms           重试间隔（默认 200ms）
 *   editor-reflow-only         true=仅 EDITOR/OWNER/平台 ADMIN 的负反馈自动回流
 *   max-remark-length          备注截断长度
 *   sample-top-chunks          回流样本保存的召回分片条数
 *   audit-enabled              审计开关（tool_name=kb-feedback）
 *   metrics-enabled            Micrometer 指标开关
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.retrieval.feedback")
public class FeedbackProperties {

    /** 反馈总开关。 */
    private boolean enabled = true;

    /** 回流开关。 */
    private boolean reflowEnabled = true;

    /** 同 (kbId, query) 回流去重窗口（秒，0=不去重）。 */
    private int dedupeWindowSeconds = 300;

    /** 单空间每日回流上限（<=0 表示不限）。 */
    private int dailyReflowLimitPerKb = 20;

    /** 异步队列容量（1~100000）。 */
    private int queueSize = 256;

    /** 落库失败最大重试次数（0~10）。 */
    private int maxRetries = 3;

    /** 重试间隔（毫秒，0~60000）。 */
    private long retryBackoffMs = 200L;

    /** true=仅 EDITOR 及以上角色的负反馈自动回流。 */
    private boolean editorReflowOnly = true;

    /** 备注最大长度（1~2000）。 */
    private int maxRemarkLength = 500;

    /** 回流样本保存的召回分片条数（1~50）。 */
    private int sampleTopChunks = 5;

    /** 审计开关。 */
    private boolean auditEnabled = true;

    /** 指标开关。 */
    private boolean metricsEnabled = true;

    /** 反馈列表分页上限（1~500）。 */
    private int maxPageSize = 50;

    /** 生效的去重窗口毫秒（0=不去重）。 */
    public long dedupeWindowMs() {
        return Math.max(0, dedupeWindowSeconds) * 1000L;
    }

    /** 生效的去重窗口秒数。 */
    public int effectiveDedupeWindowSeconds() {
        return Math.max(0, dedupeWindowSeconds);
    }

    /** 生效的分页上限（1~500）。 */
    public int effectiveMaxPageSize() {
        return Math.max(1, Math.min(500, maxPageSize));
    }

    /** 生效的每日回流上限（<=0 = 不限）。 */
    public int effectiveDailyLimit() {
        return Math.max(0, dailyReflowLimitPerKb);
    }

    /** 生效的队列容量（1~100000）。 */
    public int effectiveQueueSize() {
        return Math.max(1, Math.min(100_000, queueSize));
    }

    /** 生效的重试次数（0~10）。 */
    public int effectiveMaxRetries() {
        return Math.max(0, Math.min(10, maxRetries));
    }

    /** 生效的重试间隔（0~60000ms）。 */
    public long effectiveRetryBackoffMs() {
        return Math.max(0L, Math.min(60_000L, retryBackoffMs));
    }

    /** 生效的备注截断长度（1~2000）。 */
    public int effectiveMaxRemarkLength() {
        return Math.max(1, Math.min(2000, maxRemarkLength));
    }

    /** 生效的样分片条数（1~50）。 */
    public int effectiveTopChunks() {
        return Math.max(1, Math.min(50, sampleTopChunks));
    }
}
