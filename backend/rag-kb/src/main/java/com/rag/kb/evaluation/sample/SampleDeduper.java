package com.rag.kb.evaluation.sample;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * 采样去重器 SampleDeduper（P23 单测覆盖点：去重）
 * ----------------------------------------------------------------------------
 * 同一 (kbId, query, expId, version) 在窗口期内只采样一次，避免热点问句把
 * 采样额度刷满、标注工单全是重复样本。
 *
 * 实现：ConcurrentHashMap<key, lastMillis> + compute 原子判定；
 * 条目超过 guardSize 时清空（采样是尽力而为，重建代价极低）。
 * ============================================================================
 */
public class SampleDeduper {

    /** 条目上限（超过后整体清空，防止长期运行内存膨胀）。 */
    static final int GUARD_SIZE = 10_000;

    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();

    /**
     * 是否接受本次采样。
     *
     * @param key      去重键
     * @param nowMs    当前毫秒
     * @param windowMs 窗口毫秒（<=0 表示不去重）
     * @return true=可采样（并记录时间）
     */
    public boolean accept(String key, long nowMs, long windowMs) {
        if (key == null) {
            return false;
        }
        if (windowMs <= 0) {
            return true;
        }
        if (lastSeen.size() > GUARD_SIZE) {
            lastSeen.clear();
        }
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

    /** 当前跟踪条目数（状态接口/单测）。 */
    public int size() {
        return lastSeen.size();
    }

    /** 清空（测试/运维）。 */
    public void clear() {
        lastSeen.clear();
    }
}
