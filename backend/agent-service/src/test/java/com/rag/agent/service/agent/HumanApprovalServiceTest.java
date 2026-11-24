package com.rag.agent.service.agent;

import com.rag.common.config.ObsProperties;
import com.rag.common.entity.ApprovalEntity;
import com.rag.common.repository.ApprovalRepository;
import com.rag.common.llm.Usage;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
 * HumanApprovalService 单元测试：HITL 状态机闭环（create→approve→resume）与拒绝路径。
 * P2 项4/项7：approve 仅置位并投递异步执行；测试用「同步执行器」(Runnable::run)
 *  让 runApprovedTask 在 approve() 调用栈内立刻跑完，从而确定性断言 QUEUED→SUCCEEDED/FAILED。
 * 全部依赖 mock，不触达真实 Redis/MySQL/Ollama。
 */
class HumanApprovalServiceTest {

    /** 审批单仓库 mock */
    private ApprovalRepository repo;

    /** 上下文持久化 mock */
    private AgentContextService ctxService;

    /** 状态机（真实，验证合法迁移） */
    private final AgentStateMachine stateMachine = new AgentStateMachine();

    /** 工具注册表 mock */
    private ToolRegistry toolRegistry;

    /** 留痕 mock */
    private TokenUsageRecorder recorder;

    /** 会话服务 mock */
    private SessionService sessionService;

    /** P2 项4：同步执行器（测试用，异步任务立刻在当前线程跑完） */
    private final Executor syncExecutor = Runnable::run;

    /** 被测服务 */
    private HumanApprovalService service;

    /** 共享执行服务（P4c：执行逻辑单一来源） */
    private ApprovalExecutionService executionService;

    /** 捕获执行参数的假高危工具 */
    private CapturingTool fakeTool;

    @BeforeEach
    void setUp() {
        repo = Mockito.mock(ApprovalRepository.class);
        ctxService = Mockito.mock(AgentContextService.class);
        toolRegistry = Mockito.mock(ToolRegistry.class);
        recorder = Mockito.mock(TokenUsageRecorder.class);
        sessionService = Mockito.mock(SessionService.class);
        MetricsService metrics = new MetricsService(new ObsProperties());
        BadCaseService badCase = new BadCaseService(Mockito.mock(
                com.rag.common.repository.BadCaseRepository.class), new ObsProperties(), metrics);
        // P3：锁桩总是拿到（直接执行），保持原 approve 同步跑完语义
        com.rag.common.lock.LockService lockService = Mockito.mock(com.rag.common.lock.LockService.class);
        Mockito.when(lockService.runWithLock(Mockito.anyString(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> { ((Runnable) inv.getArgument(2)).run(); return true; });
        // P4c：执行逻辑提炼到 ApprovalExecutionService（@Async 与 MQ 共用）
        executionService = new ApprovalExecutionService(repo, ctxService, stateMachine, toolRegistry,
                recorder, metrics, badCase, sessionService, lockService, java.util.List.of());
        // P4c：dispatcher 抽象——测试用同步投递器，等价于旧 syncExecutor，让任务在 approve 栈内立刻跑完
        ApprovalTaskDispatcher dispatcher = id -> executionService.execute(id);
        service = new HumanApprovalService(repo, ctxService, stateMachine, toolRegistry,
                recorder, metrics, badCase, sessionService, dispatcher, java.util.List.of());
        fakeTool = new CapturingTool();
        // P1 项3：默认 CAS 抢锁成功（affectedRows=1）；冲突用例单独 stub 为 0
        when(repo.casResolvePENDING(anyLong(), anyString(), anyString(), any(LocalDateTime.class)))
                .thenReturn(1);
    }

    /**
     * 构造一条 PENDING 审批单 + 挂起态上下文。
     *
     * @return 审批单实体
     */
    private ApprovalEntity pendingApproval() {
        ApprovalEntity e = new ApprovalEntity();
        e.setApprovalId(100L);
        e.setTaskId("task-1");
        e.setAction("delete_doc");
        e.setParams("{\"docId\":1}");
        e.setTarget("doc#1");
        e.setReason("删除文档1");
        e.setStatus("PENDING");
        e.setRequesterId("alice");
        e.setCreatedAt(LocalDateTime.now());
        return e;
    }

    /**
     * 挂起态上下文（WAITING_APPROVAL）。
     *
     * @return AgentContext
     */
    private AgentContext suspendedContext() {
        AgentContext ctx = new AgentContext();
        ctx.setTaskId("task-1");
        ctx.setSessionId(55L);
        ctx.setUserId("alice");
        ctx.setState(AgentState.WAITING_APPROVAL);
        return ctx;
    }

    @Test
    void createRequest_persistsPending() {
        when(repo.save(any(ApprovalEntity.class))).thenAnswer(inv -> {
            ApprovalEntity e = inv.getArgument(0);
            e.setApprovalId(7L);
            return e;
        });
        ApprovalEntity e = service.createRequest("t1", "alice", "delete_doc",
                Map.of("docId", 1), "doc#1", "删除文档1");
        assertEquals(7L, e.getApprovalId());
        assertEquals("PENDING", e.getStatus());
        assertEquals("delete_doc", e.getAction());
    }

    /**
     * P2 项4：approve 受理即返回 QUEUED；同步执行器下，异步任务在栈内跑完，
     * 断言执行状态流转 QUEUED→RUNNING→SUCCEEDED，工具真实执行、ctx 收敛 COMPLETED。
     */
    @Test
    void approve_queuesAsyncTask_andRunsToSucceeded() {
        ApprovalEntity e = pendingApproval();
        when(repo.findById(100L)).thenReturn(Optional.of(e));
        AgentContext ctx = suspendedContext();
        when(ctxService.load("task-1")).thenReturn(Optional.of(ctx));
        when(toolRegistry.get("delete_doc")).thenReturn(Optional.of(fakeTool));

        HumanApprovalService.ApprovalResult r = service.approve(100L, "admin", null);

        // 受理响应：立即返回 APPROVED + QUEUED，不带最终答案（异步，由轮询接口取）
        assertEquals("APPROVED", r.status());
        assertEquals("QUEUED", r.executionState());
        assertNull(r.finalAnswer(), "异步执行受理时不应带 finalAnswer");

        // 异步任务已在同步执行器内跑完：工具按审批单参数删除 docId=1
        assertNotNull(fakeTool.executedArgs, "高危工具应被异步执行");
        assertEquals(1, ((Number) fakeTool.executedArgs.get("docId")).intValue());
        assertEquals("alice", fakeTool.executedArgs.get("__userId"),
                "__userId 必须来自 Redis 重载的上下文，而非请求线程");
        assertEquals(AgentState.COMPLETED, ctx.getState(), "恢复后应收敛到 COMPLETED");

        // 执行状态落库：先 QUEUED，再 RUNNING，最后 SUCCEEDED（带 finalAnswer）
        verify(repo, times(1)).updateExecutionState(eq(100L), eq("QUEUED"), eq(null), eq(null), eq(null));
        verify(repo, times(1)).updateExecutionState(eq(100L), eq("RUNNING"), eq(null), eq(null), eq(null));
        verify(repo, times(1)).updateExecutionState(eq(100L), eq("SUCCEEDED"),
                Mockito.argThat(a -> a != null && a.contains("已执行完成")), eq(null), eq(null));
        // 写会话 assistant 消息 + 清理挂起上下文
        verify(sessionService, times(1)).appendMessage(eq(55L), eq("assistant"), anyString(), anyInt());
        verify(ctxService, times(1)).delete("task-1");
    }

    /**
     * P2 项4：工具执行抛异常 → 执行状态 FAILED + errorMessage，仍收敛 ctx=FAILED，写坏例。
     */
    @Test
    void approve_toolFailure_marksFailedAndRecordsBadCase() {
        ApprovalEntity e = pendingApproval();
        when(repo.findById(100L)).thenReturn(Optional.of(e));
        AgentContext ctx = suspendedContext();
        when(ctxService.load("task-1")).thenReturn(Optional.of(ctx));
        Tool boom = new CapturingTool() {
            @Override
            public String execute(Map<String, Object> args) {
                throw new RuntimeException("MilIO 连接失败");
            }
        };
        when(toolRegistry.get("delete_doc")).thenReturn(Optional.of(boom));

        service.approve(100L, "admin", null);

        assertEquals(AgentState.FAILED, ctx.getState(), "工具执行失败应收敛 ctx=FAILED");
        verify(repo, times(1)).updateExecutionState(eq(100L), eq("FAILED"), eq(null),
                Mockito.argThat(m -> m != null && m.contains("MilIO")), eq("CHAT_FAILED"));
        verify(repo, times(1)).updateReason(eq(100L),
                Mockito.argThat(r -> r != null && r.contains("[执行失败]")));
    }

    /**
     * P2 项7：approve 后异步线程发现 Redis 上下文丢失（ctx=null）→ 拒绝执行高危工具，
     * 审批单置 FAILED + APPROVAL_CONTEXT_LOST，绝不无权限注入执行删除。
     */
    @Test
    void approve_contextLost_rejectsExecution_andMarksFailed() {
        ApprovalEntity e = pendingApproval();
        when(repo.findById(100L)).thenReturn(Optional.of(e));
        // Redis 中查不到该任务上下文（已过期/被清）
        when(ctxService.load("task-1")).thenReturn(Optional.empty());

        service.approve(100L, "admin", null);

        // 绝不调用工具注册表 / 绝不执行删除
        verify(toolRegistry, never()).get(anyString());
        // 审批单 FAILED + 业务错误码 APPROVAL_CONTEXT_LOST
        verify(repo, times(1)).updateExecutionState(eq(100L), eq("FAILED"), eq(null),
                eq("任务上下文已过期，请重新发起任务"), eq("APPROVAL_CONTEXT_LOST"));
        // reason 审计追加说明
        verify(repo, times(1)).updateReason(eq(100L),
                Mockito.argThat(r -> r != null && r.contains("[上下文丢失]")));
        // 无上下文可写会话 / 无可清理
        verify(sessionService, never()).appendMessage(anyLong(), anyString(), anyString(), anyInt());
    }

    @Test
    void reject_terminalFailed_andWritesRejectedMessage() {
        ApprovalEntity e = pendingApproval();
        when(repo.findById(100L)).thenReturn(Optional.of(e));
        AgentContext ctx = suspendedContext();
        when(ctxService.load("task-1")).thenReturn(Optional.of(ctx));

        HumanApprovalService.ApprovalResult r = service.reject(100L, "admin", "误操作");

        assertEquals("REJECTED", r.status());
        assertEquals(AgentState.FAILED, ctx.getState(), "拒绝后状态机应收敛到 FAILED");
        assertEquals("REJECTED", e.getStatus());
        verify(sessionService, times(1)).appendMessage(eq(55L), eq("assistant"),
                org.mockito.ArgumentMatchers.contains("该操作已被拒绝"), anyInt());
        // 拒绝路径不执行任何工具
        verify(toolRegistry, never()).get(anyString());
    }

    @Test
    void approve_concurrentCasFailure_throwsStateChanged_andDoesNotExecuteTool() {
        // P1 项3：模拟并发场景——另一个请求已抢先把 PENDING 改掉，本请求 CAS 拿到 0 行
        ApprovalEntity e = pendingApproval();
        when(repo.findById(100L)).thenReturn(Optional.of(e));
        when(repo.casResolvePENDING(anyLong(), anyString(), anyString(), any(LocalDateTime.class)))
                .thenReturn(0);

        com.rag.common.BizException ex = org.junit.jupiter.api.Assertions.assertThrows(
                com.rag.common.BizException.class,
                () -> service.approve(100L, "admin", null));
        assertEquals(com.rag.common.ErrorCode.APPROVAL_STATE_CHANGED.getCode(),
                ex.getErrorCode().getCode());
        // 抢锁失败 → 绝不执行高危工具、绝不写会话消息
        verify(toolRegistry, never()).get(anyString());
        verify(sessionService, never()).appendMessage(anyLong(), anyString(), anyString(), anyInt());
    }

    @Test
    void reject_concurrentCasFailure_throwsStateChanged() {
        ApprovalEntity e = pendingApproval();
        when(repo.findById(100L)).thenReturn(Optional.of(e));
        when(repo.casResolvePENDING(anyLong(), anyString(), anyString(), any(LocalDateTime.class)))
                .thenReturn(0);

        com.rag.common.BizException ex = org.junit.jupiter.api.Assertions.assertThrows(
                com.rag.common.BizException.class,
                () -> service.reject(100L, "admin", "误操作"));
        assertEquals(com.rag.common.ErrorCode.APPROVAL_STATE_CHANGED.getCode(),
                ex.getErrorCode().getCode());
        verify(sessionService, never()).appendMessage(anyLong(), anyString(), anyString(), anyInt());
    }

    /**
     * 捕获执行参数的假工具（不触达 DocService/MinIO/Milvus）。
     */
    static class CapturingTool implements Tool {
        /** 执行时收到的参数 */
        Map<String, Object> executedArgs;

        @Override
        public String name() {
            return "delete_doc";
        }

        @Override
        public String description() {
            return "测试假工具";
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of();
        }

        @Override
        public String execute(Map<String, Object> args) {
            this.executedArgs = args;
            return "docId=" + args.get("docId") + " 删除成功";
        }

        @Override
        public boolean isHighRisk() {
            return true;
        }

        @Override
        public String approvalReason() {
            return "测试";
        }
    }
}
