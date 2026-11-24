package com.rag.kb.diagnose.rule;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 单空间指标快照 MetricSnapshot（P25）
 * ----------------------------------------------------------------------------
 * overall 为该空间所有分组合并口径；groups 为「空间×实验组×策略签名」细分，
 * 用于根因定位到具体实验分组/策略（门禁⑥ 区分全局问题与单组漂移）。
 * ============================================================================
 */
@Data
public class MetricSnapshot {

    /** 空间 ID。 */
    private String kbId;

    /** 窗口起点。 */
    private LocalDateTime from;

    /** 窗口终点。 */
    private LocalDateTime to;

    /** 空间整体指标。 */
    private GroupMetric overall;

    /** 分组指标。 */
    private List<GroupMetric> groups = new ArrayList<>();

    /** 样本总数。 */
    private int sampleCount;

    /** 达到最小样本量的分组。 */
    public List<GroupMetric> groupsWithEnough(int minSamples) {
        List<GroupMetric> list = new ArrayList<>();
        for (GroupMetric g : groups) {
            if (g.getSampleCount() >= Math.max(1, minSamples)) {
                list.add(g);
            }
        }
        return list;
    }
}
