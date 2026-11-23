package com.rag.kb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 检索质量评估配置 EvaluationProperties（P23，前缀 rag.retrieval.evaluation）
 * ----------------------------------------------------------------------------
 * 全部键支持 Nacos 下发热刷新（ConfigurationPropertiesRebinder 就地重绑）：
 *   enabled            采样总开关（false=完全旁路，检索行为与 P22 一致）
 *   sample-rate        采样比例 0.0~1.0（clamp，按 kb 维度随机）
 *   max-samples-per-kb 单空间样本上限（超出后异步写线程丢弃，不报错）
 *   queue-size         采样队列容量（满则丢弃样本并告警，绝不阻塞检索）
 *   dedup-window-seconds 同 (kb,query,exp,version) 去重窗口
 *   sample-top-chunks  样本保存的融合结果条数（默认 5，最多 50）
 *   max-page-size      样本分页上限（clamp 1~200）
 *   export-max-rows    CSV 导出最大行数（clamp 1~50000）
 *   annotation-enabled 标注工单开关（false=可读存量、不可新建工单/打分）
 *   audit-enabled      审计开关（tool_name=kb-evaluation）
 *   metrics-enabled    Micrometer 指标开关
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.retrieval.evaluation")
public class EvaluationProperties {

    /** 采样总开关。 */
    private boolean enabled = false;

    /** 采样比例（0~1，越界 clamp）。 */
    private double sampleRate = 0.1;

    /** 单空间样本上限（<=0 表示不限）。 */
    private int maxSamplesPerKb = 2000;

    /** 采样队列容量（1~100000）。 */
    private int queueSize = 512;

    /** 去重窗口（秒，0=不去重）。 */
    private int dedupWindowSeconds = 60;

    /** 样本保存的融合结果条数（1~50）。 */
    private int sampleTopChunks = 5;

    /** 样本分页上限（1~200）。 */
    private int maxPageSize = 50;

    /** CSV 导出最大行数（1~50000）。 */
    private int exportMaxRows = 5000;

    /** 标注工单开关。 */
    private boolean annotationEnabled = true;

    /** 审计开关。 */
    private boolean auditEnabled = true;

    /** 指标开关。 */
    private boolean metricsEnabled = true;

    /** 生效的采样比例（clamp 0~1）。 */
    public double effectiveSampleRate() {
        if (Double.isNaN(sampleRate) || sampleRate <= 0) {
            return 0.0;
        }
        return Math.min(1.0, sampleRate);
    }

    /** 生效的队列容量（至少 1）。 */
    public int effectiveQueueSize() {
        return Math.max(1, Math.min(100_000, queueSize));
    }

    /** 生效的单空间上限（<=0 = 不限）。 */
    public int effectiveMaxSamplesPerKb() {
        return Math.max(0, maxSamplesPerKb);
    }

    /** 生效的去重窗口毫秒（0=不去重）。 */
    public long dedupWindowMs() {
        return Math.max(0, dedupWindowSeconds) * 1000L;
    }

    /** 生效的样本分片条数（1~50）。 */
    public int effectiveTopChunks() {
        return Math.max(1, Math.min(50, sampleTopChunks));
    }

    /** 生效的分页上限（1~200）。 */
    public int effectiveMaxPageSize() {
        return Math.max(1, Math.min(200, maxPageSize));
    }

    /** 生效的导出行数（1~50000）。 */
    public int effectiveExportMaxRows() {
        return Math.max(1, Math.min(50_000, exportMaxRows));
    }
}
