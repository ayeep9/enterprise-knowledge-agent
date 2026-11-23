package com.rag.kb.feedback;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * 反馈回流去重器 FeedbackDeduper（P24，交付物 1 / 门禁④）
 * ----------------------------------------------------------------------------
 * 同一 (kbId, 归一化 query) 在窗口期内只回流一条样本：
 *   - 归一化：trim + 小写 + 连续空白压成单空格；
 *   - ConcurrentHashMap + compute 原子判定，避免并发重复回流；
 *   - 条目超过 guard 上限整体清空（回流是尽力而为，重建代价极低）。
 *
 * 注意：去重只作用于「回流」，反馈事件本身每次都会留痕（审计+指标）。
 * ============================================================================
 */
public class FeedbackDeduper {

    /** 条目上限。 */
    static final int GUARD_SIZE = 20_000;

    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();

    /**
     * 是否接受本次回流。
     *
     * @param kbId     空间
     * @param query    问句
     * @param nowMs    当前毫秒
     * @param windowMs 窗口毫秒（<=0 表示不去重）
     * @return true=可回流（并记录时间）
     */
    public boolean accept(String kbId, String query, long nowMs, long windowMs) {
        if (kbId == null || kbId.isBlank()) {
            return false;
        }
        if (windowMs <= 0) {
            return true;
        }
        if (lastSeen.size() > GUARD_SIZE) {
            lastSeen.clear();
        }
        String normalized = normalize(query);
        // 空问句共用占位键：允许首条回流，窗口内后续同空间空问句被去重（而非整体拒绝回流）
        String key = kbId + "|" + (normalized.isEmpty() ? "_blank_" : normalized);
        boolean[] accepted = new boolean[1];
        lastSeen.compute(key, (k, last) -> {
            if (last == null || nowMs - last >= windowMs) {
                accepted[0] = true;
                return nowMs;
            }
            return last;
        });
        return accepted[0];
    }

    /** 归一化问句（去重键片段，单测可复用）。 */
    public static String normalize(String query) {
        if (query == null) {
            return "";
        }
        return query.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    /** 当前跟踪条目数。 */
    public int size() {
        return lastSeen.size();
    }

    /** 清空（测试/运维）。 */
    public void clear() {
        lastSeen.clear();
    }
}
