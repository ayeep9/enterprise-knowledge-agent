package com.rag.kb.diagnose.rule;

import com.rag.kb.diagnose.config.DiagnoseProperties;

/**
 * ============================================================================
 * 规则执行上下文 DiagnosisContext（P25）
 * ----------------------------------------------------------------------------
 * @param properties      诊断配置（阈值全部来自 Nacos 热刷新）
 * @param snapshot        单空间指标快照
 * @param toolFailureCount 窗口内工具调用失败数（全局口径）
 * @param traceId         本轮诊断链路 ID
 * ============================================================================
 */
public record DiagnosisContext(DiagnoseProperties properties,
                               MetricSnapshot snapshot,
                               long toolFailureCount,
                               String traceId) {
}
