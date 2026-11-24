package com.rag.agent.engine;

import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.ReActLoop;
import com.rag.common.llm.Usage;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P26 门禁④：高危拦截切面单测（仅 spring-ai 模式拦截，其余放行）。
 * 切面不绑定 pointcut 参数，从 getArgs() 读取，故两个重载都能覆盖。
 */
class AgentApprovalAspectTest {

    private HighRiskApprovalCoordinator coordinator;
    private AgentEngineSettings settings;
    private AgentApprovalAspect aspect;
    private ProceedingJoinPoint pjp;

    @BeforeEach
    void setUp() {
        coordinator = mock(HighRiskApprovalCoordinator.class);
        settings = mock(AgentEngineSettings.class);
        aspect = new AgentApprovalAspect(coordinator, settings);
        pjp = mock(ProceedingJoinPoint.class);
    }

    @Test
    void springAiMode_highRisk_suspendsAndSkipsProceed() throws Throwable {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(pjp.getArgs()).thenReturn(new Object[]{"t1", 7L, "alice", "删除文档 12", Set.of(1L)});
        MainAgent.MainAgentResult suspended = new MainAgent.MainAgentResult("需审批",
                new ArrayList<>(List.of(new ReActLoop.ReActStep("ANSWER", Map.of("note", "approval-pending")))),
                Usage.EMPTY, 55L, 1L);
        when(coordinator.suspend(anyString(), any(), anyString(), anyString(), any(), anyString()))
                .thenReturn(suspended);

        Object out = aspect.aroundHighRisk(pjp);

        assertSame(suspended, out);
        verify(pjp, never()).proceed();
        verify(coordinator).suspend("t1", 7L, "alice", "删除文档 12", Set.of(1L),
                AgentEngineSettings.MODE_SPRING_AI);
    }

    @Test
    void springAiMode_normalQuery_proceeds() throws Throwable {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        // 6 参重载：最后一个是 onToken
        when(pjp.getArgs()).thenReturn(new Object[]{"t1", 7L, "alice", "报销流程是什么", Set.of(), null});
        when(pjp.proceed()).thenReturn("ok");

        Object out = aspect.aroundHighRisk(pjp);

        assertEquals("ok", out);
        verify(coordinator, never()).suspend(anyString(), any(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void selfBuiltMode_neverIntercepts() throws Throwable {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SELF_BUILT);
        when(pjp.getArgs()).thenReturn(new Object[]{"t1", 7L, "alice", "删除文档 12", Set.of()});
        when(pjp.proceed()).thenReturn("self");

        Object out = aspect.aroundHighRisk(pjp);

        assertEquals("self", out);
        verify(coordinator, never()).suspend(anyString(), any(), anyString(), anyString(), any(), anyString());
    }
}
