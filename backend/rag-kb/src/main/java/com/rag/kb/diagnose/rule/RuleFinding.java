package com.rag.kb.diagnose.rule;

import java.util.List;

/**
 * ============================================================================
 * 规则命中结果 RuleFinding（P25）
 * ----------------------------------------------------------------------------
 * 一条 finding = 一个「待开单」的异常事实：规则名 + 根因 + 归属维度
 * （空间/实验组/版本/策略签名）+ 阈值与当前值 + 证据样本（traceId / sampleId）。
 * 引擎负责去噪、去重、静默与落库，规则本身不写库。
 * ============================================================================
 *
 * @param ruleName     触发规则名（细粒度，如 LOW_RECALL / AB_GROUP_DIVERGENCE）
 * @param rootCause    根因分类
 * @param kbId         归属空间（全局规则为 GLOBAL）
 * @param expId        实验 ID（可空）
 * @param version      实验版本（可空）
 * @param strategySig  融合策略签名（可空）
 * @param threshold    触发阈值
 * @param currentValue 当前指标值
 * @param detail       可读描述
 * @param sampleIds    证据样本 ID（最多 5 条）
 * @param traceId      证据链路 ID（可空）
 */
public record RuleFinding(String ruleName,
                          RootCauseType rootCause,
                          String kbId,
                          String expId,
                          String version,
                          String strategySig,
                          double threshold,
                          double currentValue,
                          String detail,
                          List<Long> sampleIds,
                          String traceId) {

    /** 全局（非空间）规则的归属标识。 */
    public static final String GLOBAL_SCOPE = "__global__";
}
