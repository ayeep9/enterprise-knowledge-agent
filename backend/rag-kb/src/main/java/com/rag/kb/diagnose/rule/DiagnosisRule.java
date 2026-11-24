package com.rag.kb.diagnose.rule;

import java.util.List;

/**
 * ============================================================================
 * 诊断规则 SPI DiagnosisRule（P25 交付物 1）
 * ----------------------------------------------------------------------------
 * 可插拔：新增规则只需实现本接口并注册为 Spring Bean（DiagnoseConfiguration），
 * 引擎按 List<DiagnosisRule> 全量执行；单条规则抛异常只跳过该规则（不影响其它规则）。
 * 后续接入 LLM 辅助诊断时，新增一个实现即可，规则兜底始终保留。
 * ============================================================================
 */
public interface DiagnosisRule {

    /** 规则集名称（日志/状态展示）。 */
    String name();

    /**
     * 评估一个空间快照。
     *
     * @param ctx 上下文
     * @return 命中列表（无命中返回空列表，禁止返回 null）
     */
    List<RuleFinding> evaluate(DiagnosisContext ctx);
}
