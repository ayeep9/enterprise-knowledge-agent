package com.rag.rag.retrieve.strategy;

/**
 * ============================================================================
 * 融合策略审计出口 FusionAuditSink（P21，门禁⑩审计埋点）
 * ----------------------------------------------------------------------------
 * 定义在 rag-service（策略变更监听器所在模块），由 rag-kb 的
 * {@code FusionStrategyAuditPublisher} 实现并落 agent_tool_audit（tool_name=kb-fusion-strategy），
 * 从而保持「rag-service 不依赖审计模块」的分层约束。
 *
 * 实现约定：必须自行吞掉所有异常（审计失败不得影响检索/配置刷新）。
 * ============================================================================
 */
public interface FusionAuditSink {

    /**
     * 记录一次融合配置变更。
     *
     * @param event        事件：STRATEGY_CHANGED（策略名变化）| PARAMS_CHANGED（仅参数变化）
     * @param oldSignature 变更前签名
     * @param newSignature 变更后签名
     * @param newParam     变更后参数快照
     */
    void onFusionConfigChanged(String event, String oldSignature, String newSignature, FusionParam newParam);
}
