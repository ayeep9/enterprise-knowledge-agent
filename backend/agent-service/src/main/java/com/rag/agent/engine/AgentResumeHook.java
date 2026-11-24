package com.rag.agent.engine;

import com.rag.agent.service.agent.AgentContext;
import com.rag.common.entity.ApprovalEntity;

import java.util.Optional;

/**
 * ============================================================================
 * 审批恢复钩子 AgentResumeHook（P26：审批通过后让 SpringAI 引擎续跑）
 * ----------------------------------------------------------------------------
 * 调用点：ApprovalExecutionService 执行完高危工具后遍历所有钩子。
 *   返回 Optional.of(answer) 表示该钩子已接管续跑，最终答案采用其返回值；
 *   返回 Optional.empty() 表示「与本次审批无关」，调用方回落到原有话术。
 * 说明：自研引擎不需要钩子（MainAgent 不在本轮上下文中，由审批执行直接落答案）。
 */
public interface AgentResumeHook {

    /** 引擎标识（审计/日志）。 */
    String engine();

    /**
     * 审批通过、高危工具执行成功后触发续跑。
     *
     * @param approval   审批单
     * @param ctx        Agent 上下文（可能为 null，实现需容错）
     * @param toolOutput 工具执行输出
     * @return 续跑得到的最终答案；空表示未接管
     */
    Optional<String> onApproved(ApprovalEntity approval, AgentContext ctx, String toolOutput);

    /**
     * 审批拒绝时释放快照（默认无操作）。
     */
    default void onRejected(ApprovalEntity approval, AgentContext ctx) {
        // 默认无操作
    }
}
