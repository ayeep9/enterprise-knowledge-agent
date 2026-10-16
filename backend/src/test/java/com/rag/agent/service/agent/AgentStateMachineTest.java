package com.rag.agent.service.agent;

import com.rag.agent.common.BizException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AgentStateMachine 单元测试：合法/非法状态迁移表。
 */
class AgentStateMachineTest {

    /** 被测状态机 */
    private final AgentStateMachine sm = new AgentStateMachine();

    @Test
    void idleToRunning_isAllowed() {
        assertTrue(sm.canTransition(AgentState.IDLE, AgentState.RUNNING));
    }

    @Test
    void runningToToolWait_isAllowed() {
        assertTrue(sm.canTransition(AgentState.RUNNING, AgentState.TOOL_WAIT));
    }

    @Test
    void toolWaitToRunning_isAllowed() {
        assertTrue(sm.canTransition(AgentState.TOOL_WAIT, AgentState.RUNNING));
    }

    @Test
    void runningToCompleted_isAllowed() {
        assertTrue(sm.canTransition(AgentState.RUNNING, AgentState.COMPLETED));
    }

    @Test
    void idleToCompleted_isIllegal() {
        assertFalse(sm.canTransition(AgentState.IDLE, AgentState.COMPLETED));
    }

    @Test
    void terminalState_noOutgoing() {
        assertFalse(sm.canTransition(AgentState.COMPLETED, AgentState.RUNNING));
        assertFalse(sm.canTransition(AgentState.FAILED, AgentState.RUNNING));
    }

    @Test
    void transitionOnContext_updatesState() {
        AgentContext ctx = new AgentContext();
        ctx.setState(AgentState.IDLE);
        sm.transition(ctx, AgentState.RUNNING);
        assertEquals(AgentState.RUNNING, ctx.getState());
    }

    @Test
    void illegalTransition_throwsBizException() {
        AgentContext ctx = new AgentContext();
        ctx.setState(AgentState.COMPLETED);
        assertThrows(BizException.class, () -> sm.transition(ctx, AgentState.RUNNING));
        // 合法迁移不抛
        assertDoesNotThrow(() -> sm.transition(newCtxAt(AgentState.IDLE), AgentState.RUNNING));
    }

    /**
     * 构造指定初始状态的上下文。
     *
     * @param state 初始状态
     * @return AgentContext
     */
    private AgentContext newCtxAt(AgentState state) {
        AgentContext ctx = new AgentContext();
        ctx.setState(state);
        return ctx;
    }
}
