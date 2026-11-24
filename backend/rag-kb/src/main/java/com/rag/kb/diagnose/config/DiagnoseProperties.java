package com.rag.kb.diagnose.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 诊断与告警配置 DiagnoseProperties（P25，前缀 rag.diagnose）
 * ----------------------------------------------------------------------------
 * 所有阈值/开关均支持 Nacos 热刷新（ConfigurationPropertiesRebinder 就地重绑），
 * 仅 fixed-delay-ms / initial-delay-ms 属于调度器注册期参数（改后需重启调度线程）。
 * 规则级开关：rules.<RULE_NAME>=false 可单独关停某条规则。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.diagnose")
public class DiagnoseProperties {

    /** 诊断总开关（false=调度直接跳过，链路与 P24 完全一致）。 */
    private boolean enabled = false;

    /** 统计窗口（分钟）。 */
    private int windowMinutes = 5;

    /** 调度间隔（毫秒）。 */
    private long fixedDelayMs = 300_000L;

    /** 首次延迟（毫秒）。 */
    private long initialDelayMs = 60_000L;

    /** 单轮最多加载样本数（防止大表拖垮，按 sampleId 倒序截取）。 */
    private int maxSamples = 5000;

    /** 分组最小样本量（低于该值不判定，防小样本误报）。 */
    private int minSamples = 5;

    /** 低召回判定：命中片数 <= 该值视为低召回。 */
    private int recallMinHits = 1;

    /** 低召回占比阈值。 */
    private double lowRecallRatio = 0.5;

    /** 召回过多判定：平均命中片数 >= 该值。 */
    private double excessiveRecallAvgHits = 8.0;

    /** 负反馈占比阈值。 */
    private double negFeedbackRatio = 0.15;

    /** 缓存命中率下限（<= 该值触发 CACHE_HIT_DROP）。 */
    private double cacheHitRateFloor = 0.2;

    /** P95 耗时阈值（毫秒）。 */
    private long p95LatencyMs = 5000L;

    /** 单次检索超时阈值（毫秒，用于超时占比）。 */
    private long timeoutMs = 3000L;

    /** 超时占比阈值。 */
    private double timeoutRatio = 0.2;

    /** 空召回占比阈值（索引异常）。 */
    private double emptyRecallRatio = 0.5;

    /** 高分无效：平均命中片数不低于该值。 */
    private double highScoreInvalidMinHits = 3.0;

    /** 高分无效：平均有用性不高于该值。 */
    private double highScoreInvalidUsefulness = 3.0;

    /** 策略/分组分化阈值（指标差值）。 */
    private double strategyDivergenceDelta = 0.25;

    /** 工具调用失败数阈值（全局口径）。 */
    private int toolFailureCount = 3;

    /** 同空间同根因去噪窗口（秒）。 */
    private int dedupeSeconds = 60;

    /** OPEN 工单上限（达到后只落审计，不再新增）。 */
    private int maxOpenTickets = 50;

    /** 默认静默时长（分钟）。 */
    private int silenceMinutes = 60;

    /** 默认抑制时长（小时）。 */
    private int suppressHours = 24;

    /** 列表分页上限。 */
    private int maxPageSize = 50;

    /** 导出最大行数。 */
    private int exportMaxRows = 2000;

    /** 诊断锁 TTL（秒）。 */
    private int lockTtlSeconds = 120;

    /** 审计开关（tool_name=kb-alarm）。 */
    private boolean auditEnabled = true;

    /** 指标开关。 */
    private boolean metricsEnabled = true;

    /** 规则级开关：rules.LOW_RECALL=false 关闭单条规则。 */
    private Map<String, Boolean> rules = new LinkedHashMap<>();

    /** 生效窗口（1~1440 分钟）。 */
    public int effectiveWindowMinutes() {
        return Math.max(1, Math.min(1440, windowMinutes));
    }

    /** 生效样本上限（100~100000）。 */
    public int effectiveMaxSamples() {
        return Math.max(100, Math.min(100_000, maxSamples));
    }

    /** 生效最小样本量（至少 1）。 */
    public int effectiveMinSamples() {
        return Math.max(1, minSamples);
    }

    /** 生效去噪窗口（秒，0=不去噪）。 */
    public int effectiveDedupeSeconds() {
        return Math.max(0, dedupeSeconds);
    }

    /** 生效 OPEN 工单上限（<=0 不限）。 */
    public int effectiveMaxOpenTickets() {
        return maxOpenTickets;
    }

    /** 生效分页上限（1~200）。 */
    public int effectiveMaxPageSize() {
        return Math.max(1, Math.min(200, maxPageSize));
    }

    /** 生效导出上限（1~20000）。 */
    public int effectiveExportMaxRows() {
        return Math.max(1, Math.min(20_000, exportMaxRows));
    }

    /** 生效锁 TTL（10~3600 秒）。 */
    public int effectiveLockTtlSeconds() {
        return Math.max(10, Math.min(3600, lockTtlSeconds));
    }

    /** 窗口起点。 */
    public LocalDateTime windowStart(LocalDateTime now) {
        return now.minusMinutes(effectiveWindowMinutes());
    }

    /** 规则是否启用（大小写不敏感；未配置=启用）。 */
    public boolean isRuleEnabled(String ruleName) {
        if (ruleName == null || rules == null || rules.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, Boolean> e : rules.entrySet()) {
            if (ruleName.equalsIgnoreCase(e.getKey())) {
                return e.getValue() == null || e.getValue();
            }
        }
        return true;
    }
}
