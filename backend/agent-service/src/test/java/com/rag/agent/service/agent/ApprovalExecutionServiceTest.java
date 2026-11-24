package com.rag.agent.service.agent;

import com.rag.common.ErrorCode;
import com.rag.common.config.ObsProperties;
import com.rag.common.entity.ApprovalEntity;
import com.rag.common.repository.ApprovalRepository;
import com.rag.common.obs.BadCaseService;
import com.rag.common.obs.MetricsService;
import com.rag.common.obs.TokenUsageRecorder;
import com.rag.common.session.SessionService;
import com.rag.rag.tool.Tool;
import com.rag.rag.tool.ToolRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4c：ApprovalExecutionService 幂等与状态流转单测（@Async 与 MQ 消费者共用入口）。
 * 全部依赖 mock，不触达真实 Redis/MySQL。
 */
class ApprovalExecutionServiceTest {

    private ApprovalRepository repo;
    private AgentContextService ctxService;
    private final AgentStateMachine stateMachine = new AgentStateMachine();
    private ToolRegistry toolRegistry;
    private ApprovalExecutionService service;

    @BeforeEach
    void setUp() {
        repo = Mockito.mock(ApprovalRepository.class);
        ctxService = Mockito.mock(AgentContextService.class);
        toolRegistry = Mockito.mock(ToolRegistry.class);
        TokenUsageRecorder recorder = Mockito.mock(TokenUsageRecorder.class);
        SessionService sessionService = Mockito.mock(SessionService.class);
        MetricsService metrics = new MetricsService(new ObsProperties());
        BadCaseService badCase = new BadCaseService(Mockito.mock(
                com.rag.common.repository.BadCaseRepository.class), new ObsProperties(), metrics);
        // P3 测试桩：锁总是拿到（直接执行），保持原状态流转断言
        com.rag.common.lock.LockService lockService = Mockito.mock(com.rag.common.lock.LockService.class);
        Mockito.when(lockService.runWithLock(Mockito.anyString(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> { ((Runnable) inv.getArgument(2)).run(); return true; });
        service = new ApprovalExecutionService(repo, ctxService, stateMachine, toolRegistry,
                recorder, metrics, badCase, sessionService, lockService, java.util.List.of());
    }

    private ApprovalEntity approval(String status, String execState) {
        ApprovalEntity e = new ApprovalEntity();
        e.setApprovalId(200L);
        e.setTaskId("task-x");
        e.setAction("delete_doc");
        e.setParams("{\"docId\":3}");
        e.setTarget("doc#3");
        e.setReason("删除文档3");
        e.setStatus(status);
        e.setExecutionState(execState);
        e.setCreatedAt(LocalDateTime.now());
        return e;
    }

    private AgentContext suspendedCtx() {
        AgentContext ctx = new AgentContext();
        ctx.setTaskId("task-x");
        ctx.setSessionId(77L);
        ctx.setUserId("alice");
        ctx.setState(AgentState.WAITING_APPROVAL);
        return ctx;
    }

    /**
     * 幂等键：审批单已是 SUCCEEDED（重复投递/多实例竞争）→ 直接跳过，绝不二次执行删除。
     */
    @Test
    void notQueued_skipsExecution() {
        when(repo.findById(200L)).thenReturn(Optional.of(approval("APPROVED", "SUCCEEDED")));

        service.execute(200L);

        verify(toolRegistry, never()).get(anyString());
        verify(repo, never()).updateExecutionState(anyLong(), anyString(), any(), any(), any());
    }

    /**
     * QUEUED + 上下文在 → RUNNING → 工具执行 → SUCCEEDED。
     */
    @Test
    void queued_runsToSucceeded() throws Exception {
        when(repo.findById(200L)).thenReturn(Optional.of(approval("APPROVED", "QUEUED")));
        AgentContext ctx = suspendedCtx();
        when(ctxService.load("task-x")).thenReturn(Optional.of(ctx));
        Tool ok = Mockito.mock(Tool.class);
        when(ok.execute(any())).thenReturn("docId=3 删除成功");
        when(toolRegistry.get("delete_doc")).thenReturn(Optional.of(ok));

        service.execute(200L);

        verify(toolRegistry, times(1)).get("delete_doc");
        verify(repo, times(1)).updateExecutionState(eq(200L), eq("RUNNING"), eq(null), eq(null), eq(null));
        verify(repo, times(1)).updateExecutionState(eq(200L), eq("SUCCEEDED"),
                Mockito.argThat(a -> a != null && a.contains("已执行完成")), eq(null), eq(null));
    }

    /**
     * 上下文丢失（Redis ctx=null）→ 拒绝执行，FAILED + APPROVAL_CONTEXT_LOST。
     */
    @Test
    void contextLost_marksFailed_noTool() {
        when(repo.findById(200L)).thenReturn(Optional.of(approval("APPROVED", "QUEUED")));
        when(ctxService.load("task-x")).thenReturn(Optional.empty());

        service.execute(200L);

        verify(toolRegistry, never()).get(anyString());
        verify(repo, times(1)).updateExecutionState(eq(200L), eq("FAILED"), eq(null),
                eq(ErrorCode.APPROVAL_CONTEXT_LOST.getMessage()), eq("APPROVAL_CONTEXT_LOST"));
    }

    /**
     * 工具抛异常 → FAILED + CHAT_FAILED。
     */
    @Test
    void toolFailure_marksFailed() throws Exception {
        when(repo.findById(200L)).thenReturn(Optional.of(approval("APPROVED", "QUEUED")));
        AgentContext ctx = suspendedCtx();
        when(ctxService.load("task-x")).thenReturn(Optional.of(ctx));
        Tool boom = Mockito.mock(Tool.class);
        when(boom.execute(any())).thenThrow(new RuntimeException("MinIO 挂了"));
        when(toolRegistry.get("delete_doc")).thenReturn(Optional.of(boom));

        service.execute(200L);

        verify(repo, times(1)).updateExecutionState(eq(200L), eq("FAILED"), eq(null),
                Mockito.argThat(m -> m != null && m.contains("MinIO")), eq("CHAT_FAILED"));
    }
}
