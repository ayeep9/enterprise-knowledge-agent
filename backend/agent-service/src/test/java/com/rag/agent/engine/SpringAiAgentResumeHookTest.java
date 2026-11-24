package com.rag.agent.engine;

import com.rag.agent.service.agent.AgentContext;
import com.rag.common.entity.AgentSnapshotEntity;
import com.rag.common.entity.ApprovalEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P26 门禁④：审批通过后续跑钩子单测（幂等 / 跳过 / 失败兜底）。
 */
class SpringAiAgentResumeHookTest {

    private SpringAiAlibabaAgentEngine engine;
    private AgentSnapshotService snapshotService;
    private AgentEngineSettings settings;
    private AgentEngineMetrics metrics;
    private SpringAiAgentResumeHook hook;

    @BeforeEach
    void setUp() {
        engine = mock(SpringAiAlibabaAgentEngine.class);
        snapshotService = mock(AgentSnapshotService.class);
        settings = mock(AgentEngineSettings.class);
        metrics = mock(AgentEngineMetrics.class);
        hook = new SpringAiAgentResumeHook(engine, snapshotService, settings, metrics);
        when(settings.springAiEnabled()).thenReturn(true);
        when(engine.available()).thenReturn(true);
    }

    private ApprovalEntity approval() {
        ApprovalEntity a = new ApprovalEntity();
        a.setApprovalId(55L);
        a.setTaskId("task-1");
        a.setAction("delete_doc");
        a.setTarget("doc#12");
        return a;
    }

    private AgentSnapshotEntity snapshot(String status) {
        AgentSnapshotEntity s = new AgentSnapshotEntity();
        s.setTaskId("task-1");
        s.setQueryText("删除文档 12");
        s.setStatus(status);
        s.setEngine("spring-ai-alibaba");
        return s;
    }

    @Test
    void onApproved_skipsWhenSpringAiDisabled() {
        when(settings.springAiEnabled()).thenReturn(false);

        Optional<String> out = hook.onApproved(approval(), new AgentContext(), "ok");

        assertTrue(out.isEmpty());
        verify(snapshotService, never()).find(anyString());
    }

    @Test
    void onApproved_skipsWhenEngineUnavailable() {
        when(engine.available()).thenReturn(false);

        assertTrue(hook.onApproved(approval(), new AgentContext(), "ok").isEmpty());
        verify(snapshotService, never()).find(anyString());
    }

    @Test
    void onApproved_skipsWhenSnapshotMissing() {
        when(snapshotService.find("task-1")).thenReturn(Optional.empty());

        assertTrue(hook.onApproved(approval(), new AgentContext(), "ok").isEmpty());
        verify(engine, never()).resume(any(), any(), anyString());
    }

    @Test
    void onApproved_skipsWhenSnapshotNotPending() {
        when(snapshotService.find("task-1")).thenReturn(Optional.of(snapshot(AgentSnapshotService.STATUS_RESUMED)));

        assertTrue(hook.onApproved(approval(), new AgentContext(), "ok").isEmpty());
        verify(engine, never()).resume(any(), any(), anyString());
    }

    @Test
    void onApproved_resumesAndMarksResumed() {
        AgentSnapshotEntity snap = snapshot(AgentSnapshotService.STATUS_PENDING);
        when(snapshotService.find("task-1")).thenReturn(Optional.of(snap));
        when(engine.resume(any(), any(), anyString())).thenReturn("已删除文档 12，并保留审计记录。");
        when(snapshotService.markResumed(eq("task-1"), anyString())).thenReturn(true);

        Optional<String> out = hook.onApproved(approval(), new AgentContext(), "docId=12 deleted");

        assertEquals(Optional.of("已删除文档 12，并保留审计记录。"), out);
        verify(snapshotService).markResumed(eq("task-1"), eq("已删除文档 12，并保留审计记录。"));
        verify(metrics).recordRun(eq("spring-ai-alibaba-resume"), anyLong(), eq(true));
    }

    @Test
    void onApproved_blankAnswerKeepsToolScript() {
        when(snapshotService.find("task-1")).thenReturn(Optional.of(snapshot(AgentSnapshotService.STATUS_PENDING)));
        when(engine.resume(any(), any(), anyString())).thenReturn("  ");

        assertTrue(hook.onApproved(approval(), new AgentContext(), "ok").isEmpty());
        verify(snapshotService, never()).markResumed(anyString(), anyString());
    }

    @Test
    void onApproved_duplicateResumeIsIdempotent() {
        when(snapshotService.find("task-1")).thenReturn(Optional.of(snapshot(AgentSnapshotService.STATUS_PENDING)));
        when(engine.resume(any(), any(), anyString())).thenReturn("答案");
        when(snapshotService.markResumed(eq("task-1"), anyString())).thenReturn(false);

        assertTrue(hook.onApproved(approval(), new AgentContext(), "ok").isEmpty());
    }

    @Test
    void onApproved_resumeFailureReturnsEmptyAndRecordsFailure() {
        when(snapshotService.find("task-1")).thenReturn(Optional.of(snapshot(AgentSnapshotService.STATUS_PENDING)));
        when(engine.resume(any(), any(), anyString())).thenThrow(new IllegalStateException("llm down"));

        assertTrue(hook.onApproved(approval(), new AgentContext(), "ok").isEmpty());
        verify(metrics).recordRun(eq("spring-ai-alibaba-resume"), anyLong(), eq(false));
    }

    @Test
    void onRejected_marksSnapshotRejected() {
        hook.onRejected(approval(), new AgentContext());

        verify(snapshotService).markRejected("task-1");
    }

    @Test
    void onRejected_neverThrows() {
        when(snapshotService.markRejected("task-1")).thenThrow(new RuntimeException("db down"));

        assertDoesNotThrow(() -> hook.onRejected(approval(), new AgentContext()));
    }
}
