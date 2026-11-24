package com.rag.agent.engine;

import com.rag.agent.service.agent.AgentContext;
import com.rag.agent.service.agent.AgentContextService;
import com.rag.agent.service.agent.AgentState;
import com.rag.agent.service.agent.AgentStateMachine;
import com.rag.agent.service.agent.RagSubAgent;
import com.rag.agent.service.agent.SubAgentResult;
import com.rag.agent.service.agent.WeatherSubAgent;
import com.rag.common.config.AgentProperties;
import com.rag.common.entity.AgentSnapshotEntity;
import com.rag.common.llm.Usage;
import com.rag.common.obs.BadCaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ChatModel;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P26 门禁①⑤：SpringAI 主引擎单测（不可用判定 / 高危拒绝直推 / 子代理隔离与坏例埋点）。
 * 真实推理委托给 ReactAgent，本类只覆盖不触达模型的确定性分支。
 */
class SpringAiAlibabaAgentEngineTest {

    private SpringAiChatModelProvider chatModelProvider;
    private ToolAdapter toolAdapter;
    private RagSubAgent ragSub;
    private WeatherSubAgent weatherSub;
    private AgentContextService ctxService;
    private BadCaseService badCase;
    private SpringAiAgentProperties springAiProps;
    private SpringAiAlibabaAgentEngine engine;

    @BeforeEach
    void setUp() {
        chatModelProvider = mock(SpringAiChatModelProvider.class);
        toolAdapter = mock(ToolAdapter.class);
        ragSub = mock(RagSubAgent.class);
        weatherSub = mock(WeatherSubAgent.class);
        ctxService = mock(AgentContextService.class);
        badCase = mock(BadCaseService.class);
        springAiProps = new SpringAiAgentProperties();
        engine = new SpringAiAlibabaAgentEngine(chatModelProvider, toolAdapter, ragSub, weatherSub,
                new AgentStateMachine(), ctxService, badCase, new AgentProperties(),
                springAiProps, mock(AgentEngineMetrics.class));
    }

    @Test
    void available_requiresSwitchAndModel() {
        ChatModel model = mock(ChatModel.class);
        when(chatModelProvider.get()).thenReturn(null);
        assertFalse(engine.available());

        when(chatModelProvider.get()).thenReturn(model);
        assertTrue(engine.available());

        springAiProps.setEnabled(false);
        assertFalse(engine.available(), "总开关关闭时主线不可用");
    }

    @Test
    void run_highRisk_isRejectedWithoutTouchingModel() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> engine.run("t1", 7L, "alice", "删除文档 12", Set.of(1L)));

        assertTrue(ex.getMessage().contains("HIGH_RISK"), ex.getMessage());
        verify(ragSub, never()).run(anyString(), any());
        verify(chatModelProvider, never()).get();
        verify(badCase).recordLlmError(eq("删除文档 12"), contains("HIGH_RISK"));
        assertEquals(AgentState.FAILED, lastSavedContext().getState());
    }

    @Test
    void run_ragIntentWithoutModel_wrapsErrorAndRecordsBadCase() {
        when(ragSub.run(eq("报销流程是什么"), any())).thenReturn(
                new SubAgentResult("RAG", "摘要：报销需在 30 天内提交。", List.of(3L), Usage.of(1, 2, 3), true));
        when(chatModelProvider.get()).thenReturn(null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> engine.run("t2", 7L, "alice", "报销流程是什么", Set.of(3L)));

        assertTrue(ex.getMessage().contains("ChatModel 不可用"), ex.getMessage());
        verify(badCase).recordZeroHit("报销流程是什么");
        verify(badCase).recordLlmError(eq("报销流程是什么"), anyString());
        AgentContext ctx = lastSavedContext();
        assertEquals(AgentState.FAILED, ctx.getState());
        assertEquals("RAG", ctx.getIntent());
    }

    @Test
    void resume_withoutModel_failsFast() {
        when(chatModelProvider.get()).thenReturn(null);
        AgentSnapshotEntity snapshot = new AgentSnapshotEntity();
        snapshot.setTaskId("t1");
        snapshot.setQueryText("删除文档 12");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> engine.resume(snapshot, new AgentContext(), "delete_doc 已执行"));

        assertTrue(ex.getMessage().contains("ChatModel 不可用"), ex.getMessage());
    }

    private AgentContext lastSavedContext() {
        ArgumentCaptor<AgentContext> captor = ArgumentCaptor.forClass(AgentContext.class);
        verify(ctxService, atLeastOnce()).save(captor.capture());
        return captor.getValue();
    }
}
