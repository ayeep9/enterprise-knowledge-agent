package com.rag.kb.mining;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 难例挖掘配置 MiningProperties（P29 交付物 5，prefix=rag.mining）
 * ----------------------------------------------------------------------------
 * 全部键支持 Nacos 热刷新（读时实时取 Bean 当前值，不缓存），关掉开关即回退 P28 行为：
 *   enabled=false            → 停止挖掘调度/手动挖掘，报表与存量标签仍可读；
 *   reindex-enabled=false    → 仅标记难例，不触发重索引；
 *   export-enabled=false     → 导出接口 503，挖掘报表不受影响。
 * 阈值通过 effectiveXxx() 做区间收敛，避免 Nacos 误配把批处理拖垮。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.mining")
public class MiningProperties {

    /** 挖掘总开关（false=不再产生新难例，历史标签可读）。 */
    private boolean enabled = true;

    /** 挖掘窗口（小时，按样本 created_at 过滤）。 */
    private int windowHours = 24;

    /** 单次挖掘/导出最大样本数（防止大空间全量加载）。 */
    private int maxSamples = 5000;

    /** 问句最小长度（清洗：过短样本过滤）。 */
    private int minQueryLength = 2;

    /** 问句最大长度（清洗：过长样本截断/过滤）。 */
    private int maxQueryLength = 500;

    /** 低分阈值：三维均分低于该值判 LOW_SCORE。 */
    private double lowScoreThreshold = 3.0;

    /** 零召回阈值：原始召回片数（vector+bm25 去重）低于该值判 ZERO_RECALL。 */
    private int minRecallChunks = 3;

    /** A/B 分化阈值：分组均分差（0~1 归一后）超过该值判 AB_DIVERGENCE。 */
    private double abDivergenceDelta = 0.2;

    /** A/B 分化最小分组样本数（不足不判，避免小样本噪声）。 */
    private int abMinGroupSize = 5;

    /** 自动挖掘开关（定时扫描全部有样本的空间）。 */
    private boolean autoMineEnabled = true;

    /** 自动挖掘间隔（分钟，内存节流；重启后立即执行一次）。 */
    private int autoMineIntervalMinutes = 60;

    /** 重索引触发开关（false=仅标记难例）。 */
    private boolean reindexEnabled = true;

    /** 重索引触发阈值：难例率（0~1）。 */
    private double reindexBadRateThreshold = 0.3;

    /** 重索引触发阈值：难例绝对数下限。 */
    private int reindexMinHardCases = 5;

    /** 重索引最小样本数（样本太少不触发）。 */
    private int reindexMinSamples = 10;

    /** 重索引冷却期（小时，任务终态后该空间不再自动触发）。 */
    private int reindexCooldownHours = 24;

    /** 单次重索引最大文档数（保护 Embedding/Milvus）。 */
    private int reindexMaxDocs = 50;

    /** 数据集导出开关。 */
    private boolean exportEnabled = true;

    /** 单次导出行数上限。 */
    private int exportMaxRows = 5000;

    /** 导出 SFT 的 system prompt。 */
    private String exportSystemPrompt = "你是企业知识库问答助手，请严格依据给定资料回答问题，不要编造。";

    /** 指标开关。 */
    private boolean metricsEnabled = true;

    /** 审计开关。 */
    private boolean auditEnabled = true;

    /** 有效窗口（1~720 小时）。 */
    public int effectiveWindowHours() {
        return Math.min(720, Math.max(1, windowHours));
    }

    /** 有效最大样本数（1~50000）。 */
    public int effectiveMaxSamples() {
        return Math.min(50000, Math.max(1, maxSamples));
    }

    /** 有效低分阈值（1~5）。 */
    public double effectiveLowScoreThreshold() {
        return Math.min(5.0, Math.max(1.0, lowScoreThreshold));
    }

    /** 有效零召回阈值（0~50）。 */
    public int effectiveMinRecallChunks() {
        return Math.min(50, Math.max(0, minRecallChunks));
    }

    /** 有效 A/B 分化阈值（0.01~1）。 */
    public double effectiveAbDelta() {
        return Math.min(1.0, Math.max(0.01, abDivergenceDelta));
    }

    /** 有效最小分组（2~1000）。 */
    public int effectiveAbMinGroupSize() {
        return Math.min(1000, Math.max(2, abMinGroupSize));
    }

    /** 有效 A/B 分化阈值（别名，供挖掘器调用）。 */
    public double effectiveAbDivergenceDelta() {
        return effectiveAbDelta();
    }

    /** 有效重索引难例绝对数下限（0~100000）。 */
    public int effectiveReindexMinHardCases() {
        return Math.min(100000, Math.max(0, reindexMinHardCases));
    }

    /** 有效重索引最小样本数（1~100000）。 */
    public int effectiveReindexMinSamples() {
        return Math.min(100000, Math.max(1, reindexMinSamples));
    }

    /** 有效重索引难例率阈值（别名 0.01~1）。 */
    public double effectiveReindexBadRateThreshold() {
        return effectiveBadRateThreshold();
    }

    /** 有效重索引冷却期（别名 1~720 小时）。 */
    public int effectiveReindexCooldownHours() {
        return effectiveCooldownHours();
    }

    /** 有效难例率阈值（0.01~1）。 */
    public double effectiveBadRateThreshold() {
        return Math.min(1.0, Math.max(0.01, reindexBadRateThreshold));
    }

    /** 有效冷却期（1~720 小时）。 */
    public int effectiveCooldownHours() {
        return Math.min(720, Math.max(1, reindexCooldownHours));
    }

    /** 有效重索引文档上限（1~2000）。 */
    public int effectiveReindexMaxDocs() {
        return Math.min(2000, Math.max(1, reindexMaxDocs));
    }

    /** 有效导出行数（1~50000）。 */
    public int effectiveExportMaxRows() {
        return Math.min(50000, Math.max(1, exportMaxRows));
    }

    /** 有效自动挖掘间隔（分钟，1~1440）。 */
    public int effectiveAutoMineIntervalMinutes() {
        return Math.min(1440, Math.max(1, autoMineIntervalMinutes));
    }
}
