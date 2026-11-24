package com.rag.kb.diagnose.rule;

/**
 * ============================================================================
 * 根因分类 RootCauseType（P25 交付物 1 / 口令 §三.2）
 * ----------------------------------------------------------------------------
 * 规则名（triggerRule）是细粒度触发点，根因是粗粒度归因：
 *   LOW_RECALL           召回过少（含低命中占比过高）
 *   HIGH_NEG_FEEDBACK    负反馈占比突增
 *   CACHE_HIT_DROP       缓存命中率过低/暴跌
 *   QUERY_TIMEOUT_SPIKE  检索 P95/超时占比飙升
 *   INDEX_ABNORMAL       空召回（向量/BM25 索引异常）占比过高
 *   STRATEGY_DIVERGENCE   策略签名之间 / A/B 分组之间指标分化
 *   UNKNOWN              规则可判异常但暂无明确根因（召回过多 / 高分无效 / 工具异常）
 * ============================================================================
 */
public enum RootCauseType {

    /** 召回过少。 */
    LOW_RECALL("召回不足"),
    /** 负反馈突增。 */
    HIGH_NEG_FEEDBACK("负反馈占比过高"),
    /** 缓存命中率暴跌。 */
    CACHE_HIT_DROP("缓存命中率过低"),
    /** 检索超时飙升。 */
    QUERY_TIMEOUT_SPIKE("检索耗时飙升"),
    /** 索引异常。 */
    INDEX_ABNORMAL("索引/召回链路异常"),
    /** 策略或分组分化。 */
    STRATEGY_DIVERGENCE("策略/分组指标分化"),
    /** 未归类。 */
    UNKNOWN("未归类异常");

    private final String label;

    RootCauseType(String label) {
        this.label = label;
    }

    /** 中文标签。 */
    public String label() {
        return label;
    }
}
