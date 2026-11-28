package com.rag.bridge.langchain4j.stream;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * P15 流式输出配置 StreamProperties（ai.agent.stream.*）
 * ----------------------------------------------------------------------------
 * 全部键支持 Nacos 热刷新（@ConfigurationProperties + ConfigurationPropertiesRebinder）：
 *   enabled              总开关；false=不启用标准化 SSE（回退旧流式实现）
 *   chunk-size           单次 chunk 最大字符数（分片合并上限）
 *   min-interval-ms      两次 chunk 推送的最小间隔（毫秒），避免短分片风暴
 *   throttle-enabled     false=原样透传每个模型分片（不再合并/限速）
 *   sse-timeout-seconds  SseEmitter 超时（秒），超时自动取消并回收
 *   tool-events-enabled  是否推送 tool_call/tool_result 事件
 *   tool-detail-enabled  是否推送 tool_detail 明细帧（工具名/入参摘要/出参摘要/耗时，默认关）
 *
 * 数值越界统一 clamp，避免配置错误导致线程忙等或内存膨胀。
 * ============================================================================
 */
@ConfigurationProperties(prefix = "ai.agent.stream")
public class StreamProperties {

    /** 标准化 SSE 总开关。 */
    private boolean enabled = true;

    /** 单次 chunk 最大字符数。 */
    private int chunkSize = 24;

    /** chunk 最小间隔（毫秒）。 */
    private long minIntervalMs = 40L;

    /** 是否启用分片合并/限速。 */
    private boolean throttleEnabled = true;

    /** SSE 超时（秒）。 */
    private int sseTimeoutSeconds = 120;

    /** 是否推送工具事件。 */
    private boolean toolEventsEnabled = true;

    /** P30：是否推送工具明细帧（tool_detail，含入参/出参摘要与耗时）。 */
    private boolean toolDetailEnabled = false;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getChunkSize() {
        return chunkSize;
    }

    public void setChunkSize(int chunkSize) {
        this.chunkSize = chunkSize;
    }

    public long getMinIntervalMs() {
        return minIntervalMs;
    }

    public void setMinIntervalMs(long minIntervalMs) {
        this.minIntervalMs = minIntervalMs;
    }

    public boolean isThrottleEnabled() {
        return throttleEnabled;
    }

    public void setThrottleEnabled(boolean throttleEnabled) {
        this.throttleEnabled = throttleEnabled;
    }

    public int getSseTimeoutSeconds() {
        return sseTimeoutSeconds;
    }

    public void setSseTimeoutSeconds(int sseTimeoutSeconds) {
        this.sseTimeoutSeconds = sseTimeoutSeconds;
    }

    public boolean isToolEventsEnabled() {
        return toolEventsEnabled;
    }

    public void setToolEventsEnabled(boolean toolEventsEnabled) {
        this.toolEventsEnabled = toolEventsEnabled;
    }

    public boolean isToolDetailEnabled() {
        return toolDetailEnabled;
    }

    public void setToolDetailEnabled(boolean toolDetailEnabled) {
        this.toolDetailEnabled = toolDetailEnabled;
    }

    /**
     * 生效的分片大小（1–4096）。
     *
     * @return clamp 后字符数
     */
    public int clampedChunkSize() {
        return Math.min(4096, Math.max(1, chunkSize));
    }

    /**
     * 生效的最小间隔（0–60000ms）。
     *
     * @return clamp 后毫秒
     */
    public long clampedMinIntervalMs() {
        return Math.min(60_000L, Math.max(0L, minIntervalMs));
    }

    /**
     * 生效的 SSE 超时（1–3600 秒）。
     *
     * @return clamp 后秒
     */
    public int clampedSseTimeoutSeconds() {
        return Math.min(3600, Math.max(1, sseTimeoutSeconds));
    }
}
