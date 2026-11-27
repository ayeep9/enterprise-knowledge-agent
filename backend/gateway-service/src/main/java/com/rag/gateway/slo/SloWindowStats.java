package com.rag.gateway.slo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * SLO 滑动窗口统计 SloWindowStats（P31）
 * ----------------------------------------------------------------------------
 * 内存滑动窗口：每个维度（tenant/kb/engine/model）保留窗口内的耗时、成功/失败、
 * 慢标记样本，实时计算 P95/P99/错误率/慢请求占比，供大盘与告警使用。
 * 单实例口径与 Prometheus 一致；多实例时各实例独立统计（看板按实例聚合）。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class SloWindowStats {

    private final SloProperties properties;

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    private final Map<String, Deque<Long>> qpsWindows = new ConcurrentHashMap<>();

    /** 单维度统计快照。 */
    public record Stat(long samples, long errors, double p95Ms, double p99Ms, double avgMs,
                       double errorRate, double slowRatio, long windowSeconds) {
    }

    /** 带维度标识的统计。 */
    public record DimStat(String dimType, String dimId, Stat stat) {
    }

    /**
     * 记录一次请求。
     *
     * @param dimType  维度类型（tenant/kb/engine/model）
     * @param dimId    维度值
     * @param duration 耗时（毫秒）
     * @param ok       是否成功
     * @param slow     是否慢请求
     */
    public void record(String dimType, String dimId, long duration, boolean ok, boolean slow) {
        if (dimType == null || dimId == null || dimId.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        buckets.computeIfAbsent(dimType + "|" + dimId, k -> new Bucket())
                .record(now, duration, ok, slow, properties.getWindowSeconds());
    }

    /** 读取单维度统计（无样本返回空统计）。 */
    public Stat stat(String dimType, String dimId) {
        Bucket b = buckets.get(dimType + "|" + dimId);
        return b == null ? new Stat(0, 0, 0, 0, 0, 0, 0, properties.getWindowSeconds())
                : b.snapshot(properties.getWindowSeconds());
    }

    /** 全部维度快照。 */
    public List<DimStat> snapshot() {
        List<DimStat> out = new ArrayList<>();
        buckets.forEach((key, bucket) -> {
            int idx = key.indexOf('|');
            if (idx <= 0) {
                return;
            }
            Stat stat = bucket.snapshot(properties.getWindowSeconds());
            if (stat.samples() > 0) {
                out.add(new DimStat(key.substring(0, idx), key.substring(idx + 1), stat));
            }
        });
        return out;
    }

    /**
     * 租户 QPS 准入（1 秒固定窗口）。
     *
     * @param tenantId 租户
     * @param limit    上限
     * @return true=放行
     */
    public boolean allowQps(String tenantId, int limit) {
        if (limit <= 0) {
            return true;
        }
        long now = System.nanoTime();
        Deque<Long> window = qpsWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && now - window.peekFirst() > 1_000_000_000L) {
                window.pollFirst();
            }
            if (window.size() >= limit) {
                return false;
            }
            window.addLast(now);
            return true;
        }
    }

    /** 清空（测试/演练用）。 */
    public void reset() {
        buckets.clear();
        qpsWindows.clear();
    }

    /** 单维度样本桶。 */
    private static final class Bucket {
        private final Deque<long[]> samples = new ArrayDeque<>();

        synchronized void record(long now, long duration, boolean ok, boolean slow, int windowSeconds) {
            samples.addLast(new long[]{now, duration, ok ? 1 : 0, slow ? 1 : 0});
            prune(now, windowSeconds);
        }

        synchronized Stat snapshot(int windowSeconds) {
            prune(System.currentTimeMillis(), windowSeconds);
            int n = samples.size();
            if (n == 0) {
                return new Stat(0, 0, 0, 0, 0, 0, 0, windowSeconds);
            }
            long[] durations = new long[n];
            int i = 0;
            long errors = 0;
            long slow = 0;
            long total = 0;
            for (long[] s : samples) {
                durations[i++] = s[1];
                total += s[1];
                errors += s[2] == 0 ? 1 : 0;
                slow += s[3];
            }
            java.util.Arrays.sort(durations);
            double p95 = percentile(durations, 0.95);
            double p99 = percentile(durations, 0.99);
            return new Stat(n, errors, p95, p99, (double) total / n,
                    (double) errors / n, (double) slow / n, windowSeconds);
        }

        private void prune(long now, int windowSeconds) {
            long cutoff = now - Math.max(1, windowSeconds) * 1000L;
            while (!samples.isEmpty() && samples.peekFirst()[0] < cutoff) {
                samples.pollFirst();
            }
        }

        private static double percentile(long[] sorted, double p) {
            int idx = (int) Math.ceil(p * sorted.length) - 1;
            idx = Math.max(0, Math.min(sorted.length - 1, idx));
            return sorted[idx];
        }
    }
}
