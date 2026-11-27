package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SLO 滑动窗口统计单测（P31 门禁①）：P95/P99、错误率、慢占比、QPS 准入与清空。
 */
class SloWindowStatsTest {

    private SloProperties properties;

    private SloWindowStats stats;

    @BeforeEach
    void setUp() {
        properties = new SloProperties();
        properties.setWindowSeconds(60);
        stats = new SloWindowStats(properties);
    }

    @Test
    @DisplayName("100 个样本的 P95/P99/均值/错误率/慢占比计算正确")
    void percentilesAndRates() {
        for (int i = 1; i <= 100; i++) {
            stats.record("tenant", "tenant-a", i, i != 100, i >= 91);
        }
        SloWindowStats.Stat stat = stats.stat("tenant", "tenant-a");
        assertThat(stat.samples()).isEqualTo(100);
        assertThat(stat.errors()).isEqualTo(1);
        assertThat(stat.p95Ms()).isEqualTo(95d);
        assertThat(stat.p99Ms()).isEqualTo(99d);
        assertThat(stat.avgMs()).isEqualTo(50.5d);
        assertThat(stat.errorRate()).isEqualTo(0.01d);
        assertThat(stat.slowRatio()).isEqualTo(0.1d);
        assertThat(stat.windowSeconds()).isEqualTo(60);
    }

    @Test
    @DisplayName("无样本维度返回空统计")
    void emptyStat() {
        SloWindowStats.Stat stat = stats.stat("kb", "kb-x");
        assertThat(stat.samples()).isZero();
        assertThat(stat.p95Ms()).isZero();
        assertThat(stat.errorRate()).isZero();
    }

    @Test
    @DisplayName("快照只包含有样本的维度")
    void snapshot() {
        stats.record("tenant", "tenant-a", 10, true, false);
        stats.record("kb", "kb-1", 20, true, false);
        assertThat(stats.snapshot()).hasSize(2)
                .extracting(SloWindowStats.DimStat::dimType)
                .containsExactlyInAnyOrder("tenant", "kb");
    }

    @Test
    @DisplayName("QPS 固定窗口按上限放行，超限拒绝，不同租户互不影响")
    void qpsAdmission() {
        assertThat(stats.allowQps("tenant-a", 2)).isTrue();
        assertThat(stats.allowQps("tenant-a", 2)).isTrue();
        assertThat(stats.allowQps("tenant-a", 2)).isFalse();
        assertThat(stats.allowQps("tenant-b", 2)).isTrue();
        assertThat(stats.allowQps("tenant-a", 0)).isTrue();
    }

    @Test
    @DisplayName("reset 清空窗口与 QPS 计数")
    void reset() {
        stats.record("tenant", "tenant-a", 10, true, false);
        stats.allowQps("tenant-a", 1);
        stats.reset();
        assertThat(stats.stat("tenant", "tenant-a").samples()).isZero();
        assertThat(stats.allowQps("tenant-a", 1)).isTrue();
    }
}
