package com.rag.kb.diagnose.rule;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 分组聚合指标 GroupMetric（P25 交付物 2）
 * ----------------------------------------------------------------------------
 * 聚合维度：空间 × 实验组（expId/version）× 策略签名 × 时间窗。
 * 指标口径：
 *   lowRecallRatio   命中片数 <= recall-min-hits 的样本占比
 *   negFeedbackRatio 来源 USER_FEEDBACK 的样本占比（P24 回流即负反馈）
 *   cacheHitRate     cacheStatus in (HIT_L1, HIT_L2) 占比
 *   avgUsefulness    P23 三维打分 usefulness 均值（无打分 = -1）
 *   p95LatencyMs     检索耗时 P95
 *   timeoutRatio     耗时 >= timeout-ms 的样本占比
 *   emptyRecallRatio 命中片数 = 0 的样本占比（索引/召回路异常的强信号）
 * ============================================================================
 */
@Data
public class GroupMetric {

    /** 空间 ID。 */
    private String kbId;

    /** 实验 ID（baseline 表示未分组）。 */
    private String expId;

    /** 实验版本。 */
    private String version;

    /** 融合策略签名。 */
    private String strategySig;

    /** 样本数。 */
    private int sampleCount;

    /** 平均命中片数。 */
    private double avgHits;

    /** 低召回样本占比。 */
    private double lowRecallRatio;

    /** 负反馈样本占比。 */
    private double negFeedbackRatio;

    /** 缓存命中率。 */
    private double cacheHitRate;

    /** 平均有用性（无打分 -1）。 */
    private double avgUsefulness = -1.0;

    /** 检索耗时 P95（毫秒）。 */
    private long p95LatencyMs;

    /** 超时样本占比。 */
    private double timeoutRatio;

    /** 空召回占比。 */
    private double emptyRecallRatio;

    /** 证据样本 ID（最近 5 条）。 */
    private List<Long> topSampleIds = new ArrayList<>();

    /** 证据链路 ID（最近一条）。 */
    private String topTraceId;

    /** 分组键（日志/去重使用）。 */
    public String groupKey() {
        return (expId == null ? "baseline" : expId) + "/" + (version == null ? "baseline" : version)
                + "/" + (strategySig == null ? "none" : strategySig);
    }
}
