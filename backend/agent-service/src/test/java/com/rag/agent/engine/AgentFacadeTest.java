package com.rag.agent.engine;

import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.ReActLoop;
import com.rag.common.llm.Usage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P26 门禁①②：统一门面路由 / 热切换 / 自动回退单测。
 */
class AgentFacadeTest {

    private AgentEngineSettings settings;
    private SpringAiAlibabaAgentEngine springAi;
    private SelfBuiltReActAgentEngine selfBuilt;
    private AgentEngineMetrics metrics;
    private AgentFacade facade;

    @BeforeEach
    void setUp() {
        settings = mock(AgentEngineSettings.class);
        springAi = mock(SpringAiAlibabaAgentEngine.class);
        selfBuilt = mock(SelfBuiltReActAgentEngine.class);
        metrics = mock(AgentEngineMetrics.class);
        facade = new AgentFacade(settings, springAi, selfBuilt, metrics);
        when(settings.springAiEnabled()).thenReturn(true);
        when(settings.fallbackEnabled()).thenReturn(true);
    }

    private MainAgent.MainAgentResult result(String reply) {
        return new MainAgent.MainAgentResult(reply,
                new ArrayList<>(List.of(new ReActLoop.ReActStep("DECISION", Map.of("intent", "RAG")))),
                Usage.of(1, 2, 3), 9L, 12L);
    }

    private void stubSelf() {
        when(selfBuilt.run(anyString(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(result("self"));
    }

    private void stubSpringAi() {
        when(springAi.run(anyString(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(result("main"));
    }

    @Test
    void selfBuiltMode_routesSelfBuiltAndTagsEngineStep() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SELF_BUILT);
        stubSelf();

        MainAgent.MainAgentResult r = facade.run("t1", 7L, "alice", "q", Set.of(1L));

        assertEquals("self", r.reply());
        assertEquals(9L, r.approvalId(), "approvalId 语义必须透传");
        ReActLoop.ReActStep engine = r.steps().get(0);
        assertEquals("ENGINE", engine.type());
        assertEquals(SelfBuiltReActAgentEngine.ENGINE, engine.detail().get("engine"));
        assertEquals(Boolean.FALSE, engine.detail().get("fallback"));
        assertEquals("self-built", engine.detail().get("mode"));
        assertEquals("DECISION", r.steps().get(1).type());
        verify(springAi, never()).run(anyString(), any(), anyString(), anyString(), any(), any());
        // 门禁⑦：自研分支必须按 agent_engine=self-built 独立埋点
        verify(metrics).recordRun(eq(SelfBuiltReActAgentEngine.ENGINE), anyLong(), eq(true));
    }

    @Test
    void selfBuiltThrows_recordsFailureMetric() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SELF_BUILT);
        when(selfBuilt.run(anyString(), any(), anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("built boom"));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> facade.run("t1", 7L, "alice", "q", Set.of()));

        verify(metrics).recordRun(eq(SelfBuiltReActAgentEngine.ENGINE), anyLong(), eq(false));
    }

    @Test
    void springAiMode_routesMainline() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(springAi.available()).thenReturn(true);
        stubSpringAi();

        MainAgent.MainAgentResult r = facade.run("t1", 7L, "alice", "q", Set.of());

        assertEquals("main", r.reply());
        assertEquals(SpringAiAlibabaAgentEngine.ENGINE, r.steps().get(0).detail().get("engine"));
        assertEquals(Boolean.FALSE, r.steps().get(0).detail().get("fallback"));
        verify(selfBuilt, never()).run(anyString(), any(), anyString(), anyString(), any(), any());
    }

    @Test
    void springAiDisabled_softRollbackToSelfBuilt() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(settings.springAiEnabled()).thenReturn(false);
        stubSelf();

        MainAgent.MainAgentResult r = facade.run("t1", 7L, "alice", "q", Set.of());

        assertEquals(SelfBuiltReActAgentEngine.ENGINE, r.steps().get(0).detail().get("engine"));
        verify(springAi, never()).run(anyString(), any(), anyString(), anyString(), any(), any());
    }

    @Test
    void springAiUnavailable_fallsBackWithFlag() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(springAi.available()).thenReturn(false);
        stubSelf();

        MainAgent.MainAgentResult r = facade.run("t1", 7L, "alice", "q", Set.of());

        assertEquals(SelfBuiltReActAgentEngine.ENGINE, r.steps().get(0).detail().get("engine"));
        assertEquals(Boolean.TRUE, r.steps().get(0).detail().get("fallback"));
        assertEquals("spring-ai-alibaba", r.steps().get(0).detail().get("mode"));
    }

    @Test
    void springAiThrows_fallsBackWhenEnabled() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(springAi.available()).thenReturn(true);
        when(springAi.run(anyString(), any(), anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("boom"));
        stubSelf();

        MainAgent.MainAgentResult r = facade.run("t1", 7L, "alice", "q", Set.of());

        assertEquals("self", r.reply());
        assertEquals(Boolean.TRUE, r.steps().get(0).detail().get("fallback"));
    }

    @Test
    void springAiThrowsWithoutFallback_returnsExplicitError() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(springAi.available()).thenReturn(true);
        when(settings.fallbackEnabled()).thenReturn(false);
        when(springAi.run(anyString(), any(), anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("boom"));

        MainAgent.MainAgentResult r = facade.run("t1", 7L, "alice", "q", Set.of());

        assertTrue(r.reply().contains("Agent 推理失败（SpringAI 引擎）"), r.reply());
        assertEquals(Boolean.FALSE, r.steps().get(0).detail().get("fallback"));
        assertNull(r.approvalId());
        verify(metrics).recordRun(eq(SpringAiAlibabaAgentEngine.ENGINE), eq(0L), eq(false));
        verify(selfBuilt, never()).run(anyString(), any(), anyString(), anyString(), any(), any());
    }

    @Test
    void streamToken_passedThroughToSelfBuilt() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SELF_BUILT);
        stubSelf();
        Consumer<String> onToken = t -> { };

        facade.run("t1", 7L, "alice", "q", Set.of(), onToken);

        verify(selfBuilt).run(eq("t1"), eq(7L), eq("alice"), eq("q"), any(), same(onToken));
    }

    @Test
    void status_reportsActiveEngineAndMetrics() {
        when(settings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(springAi.available()).thenReturn(true);
        when(metrics.snapshot()).thenReturn(Map.of("spring-ai-alibaba", Map.of("runs", 1)));

        Map<String, Object> st = facade.status();

        assertEquals("spring-ai-alibaba", st.get("mode"));
        assertEquals(Boolean.TRUE, st.get("springAiEnabled"));
        assertEquals(Boolean.TRUE, st.get("springAiAvailable"));
        assertEquals("spring-ai-alibaba", st.get("activeEngine"));
        assertTrue(st.containsKey("metrics"));
    }
}
