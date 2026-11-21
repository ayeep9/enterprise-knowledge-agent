package com.rag.bridge.langchain4j.stream;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * P15 分片节流器 StreamThrottleHelper
 * ----------------------------------------------------------------------------
 * 目标：模型逐 token 输出往往 1–3 字一片，直接转发会造成「短分片风暴」。
 * 规则（throttle-enabled=true）：
 *   1. 到达分片先进入缓冲；
 *   2. 缓冲达到 chunk-size → 立即切出 chunk-size 字符推送（一次一个，剩余留缓冲）；
 *   3. 否则若距上次推送 ≥ min-interval-ms → 把当前缓冲整体推送；
 *   4. 否则继续累积，等下一次分片到达或流结束 flush。
 * 关闭节流（throttle-enabled=false）：每个分片原样返回，不缓冲、不等待。
 *
 * 线程约束：单条流一个实例，方法加锁保证同一流内串行（模型回调线程可能切换）。
 * ============================================================================
 */
public class StreamThrottleHelper {

    private final int chunkSize;

    private final long minIntervalMs;

    private final boolean enabled;

    private final StringBuilder buffer = new StringBuilder();

    private long lastFlushAt;

    /**
     * 构造节流器。
     *
     * @param chunkSize     单次最大字符数
     * @param minIntervalMs 最小推送间隔（毫秒）
     * @param enabled       是否启用
     * @param startedAt     流开始时间（用于首片判定）
     */
    public StreamThrottleHelper(int chunkSize, long minIntervalMs, boolean enabled, long startedAt) {
        this.chunkSize = Math.max(1, chunkSize);
        this.minIntervalMs = Math.max(0L, minIntervalMs);
        this.enabled = enabled;
        this.lastFlushAt = startedAt;
    }

    /**
     * 接收一个模型分片。
     *
     * @param delta 增量文本
     * @param now   当前时间戳（毫秒）
     * @return 本次应推送的文本片段（可能为空列表）
     */
    public synchronized List<String> offer(String delta, long now) {
        if (delta == null || delta.isEmpty()) {
            return List.of();
        }
        if (!enabled) {
            return List.of(delta);
        }
        buffer.append(delta);
        List<String> out = new ArrayList<>(1);
        if (buffer.length() >= chunkSize) {
            out.add(take(chunkSize));
            lastFlushAt = now;
        } else if (now - lastFlushAt >= minIntervalMs) {
            out.add(take(buffer.length()));
            lastFlushAt = now;
        }
        return out;
    }

    /**
     * 流结束/取消时取出剩余缓冲（不受间隔限制）。
     *
     * @param now 当前时间戳
     * @return 剩余文本；无剩余返回空串
     */
    public synchronized String flush(long now) {
        if (!enabled || buffer.length() == 0) {
            return "";
        }
        String tail = buffer.toString();
        buffer.setLength(0);
        lastFlushAt = now;
        return tail;
    }

    /**
     * 当前缓冲字符数（观测用）。
     *
     * @return 字符数
     */
    public synchronized int buffered() {
        return buffer.length();
    }

    /**
     * 是否启用节流。
     *
     * @return true=启用
     */
    public boolean enabled() {
        return enabled;
    }

    private String take(int count) {
        int end = Math.min(count, buffer.length());
        String piece = buffer.substring(0, end);
        buffer.delete(0, end);
        return piece;
    }
}
