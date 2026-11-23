package com.rag.rag.retrieve.experiment;

/**
 * ============================================================================
 * 实验审计出口 ExperimentAuditSink（P22 交付物 9）
 * ----------------------------------------------------------------------------
 * 与 P21 的 FusionAuditSink 同构的分层做法：rag-service 只声明接口（单测可用空实现），
 * 真正落库由 rag-kb 的 ExperimentAuditPublisher 实现（复用 P12 的 agent_tool_audit 表，
 * tool_name=kb-experiment），避免 rag-service 反向依赖 agent-toolkit。
 *
 * 记录事件：EXPERIMENT_CREATED / EXPERIMENT_UPDATED / EXPERIMENT_STOPPED /
 *          EXPERIMENT_STOPPED_ALL / EXPERIMENT_OVERRIDES_RESET。
 * 实现方必须自行 try/catch：审计失败绝不影响检索与管理接口。
 * ============================================================================
 */
public interface ExperimentAuditSink {

    /**
     * 实验变更事件。
     *
     * @param event      事件类型（见类注释）
     * @param expId      实验 ID（stop-all 用 "all"）
     * @param oldPercent 变更前流量占比（可为 null）
     * @param newPercent 变更后流量占比（可为 null）
     * @param detail     附加细节（操作人、原因、生效值等）
     */
    void onExperimentChanged(String event, String expId, Integer oldPercent, Integer newPercent, String detail);
}
