package com.rag.agent.service.agent;

import com.rag.agent.common.BizException;
import com.rag.agent.common.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * ============================================================================
 * Agent 状态机 AgentStateMachine（契约 §5.6：唯一合法迁移表）
 * ----------------------------------------------------------------------------
 * 迁移表：
 *   IDLE            → RUNNING / FAILED
 *   RUNNING         → TOOL_WAIT / COMPLETED / FAILED
 *   TOOL_WAIT       → RUNNING（工具结果回灌） / WAITING_APPROVAL（P3 高风险） / FAILED
 *   WAITING_APPROVAL→ RUNNING（审批通过） / FAILED（审批驳回）
 *   COMPLETED / FAILED → 终态，不可再迁出
 *
 * 演示代码（Demo）：非法迁移直接抛业务异常（ fail-fast 演示）；
 * 生产推荐写法（Prod）：非法迁移记入 badcase/审计日志，前端给出可恢复提示。
 */
@Component
public class AgentStateMachine {

    /** 合法迁移表 */
    private static final Map<AgentState, Set<AgentState>> ALLOWED = Map.of(
            AgentState.IDLE, Set.of(AgentState.RUNNING, AgentState.FAILED),
            AgentState.RUNNING, Set.of(AgentState.TOOL_WAIT, AgentState.COMPLETED, AgentState.FAILED),
            AgentState.TOOL_WAIT, Set.of(AgentState.RUNNING, AgentState.WAITING_APPROVAL, AgentState.FAILED),
            AgentState.WAITING_APPROVAL, Set.of(AgentState.RUNNING, AgentState.FAILED),
            AgentState.COMPLETED, Set.of(),
            AgentState.FAILED, Set.of()
    );

    /**
     * 判断迁移是否合法（纯函数，便于单测）。
     *
     * @param from 源状态
     * @param to   目标状态
     * @return true=合法
     */
    public boolean canTransition(AgentState from, AgentState to) {
        return Optional.ofNullable(ALLOWED.get(from)).orElse(Set.of()).contains(to);
    }

    /**
     * 执行迁移（不合法抛异常），并同步更新上下文状态。
     *
     * @param ctx Agent 上下文
     * @param to  目标状态
     */
    public void transition(AgentContext ctx, AgentState to) {
        AgentState from = ctx.getState();
        if (!canTransition(from, to)) {
            throw new BizException(ErrorCode.CHAT_FAILED,
                    "非法 Agent 状态迁移: " + from + " → " + to);
        }
        ctx.setState(to);
    }
}
