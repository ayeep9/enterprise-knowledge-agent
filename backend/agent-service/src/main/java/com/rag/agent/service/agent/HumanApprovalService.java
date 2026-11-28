package com.rag.agent.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.engine.AgentResumeHook;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.ApprovalEntity;
import com.rag.common.repository.ApprovalRepository;
import com.rag.common.llm.Usage;
import com.rag.common.obs.BadCaseService;
import com.rag.common.obs.MetricsService;
import com.rag.common.obs.TokenUsageRecorder;
import com.rag.common.session.SessionService;
import com.rag.rag.tool.Tool;
import com.rag.rag.tool.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ============================================================================
 * 人工审批服务 HumanApprovalService（P3 HITL 闭环；P2 项4/项7 改造）
 * ----------------------------------------------------------------------------
 * 状态机联动（契约 §5.6）：
 *   RUNNING → TOOL_WAIT（MainAgent 发起高危工具判定）
 *     → WAITING_APPROVAL（落 PENDING 审批单，AgentContext 持久化 Redis）
 *     → RUNNING（approve 恢复任务，异步执行高危工具）→ COMPLETED
 *     → FAILED（reject 终止任务 / 上下文丢失拒绝执行）
 *
 * P2 项4 改造（审批执行异步化）：
 *   - approve 仅做：CAS 抢锁 PENDING→APPROVED + 置 executionState=QUEUED，
 *     然后把「执行高危工具」投递到独立线程池 approvalExecutor，HTTP 立即返回；
 *   - 执行进度/结果落 approvals.execution_state（QUEUED→RUNNING→SUCCEEDED/FAILED），
 *     前端轮询 GET /api/approvals/{id} 拿 finalAnswer/errorMessage；
 *   - 异步线程内从 Redis 重新 load(taskId) 拿上下文，绝不依赖请求线程 ThreadLocal。
 *
 * P2 项7 改造（上下文丢失兜底）：
 *   - 异步执行前若 ctx=null（Redis 上下文已过期/被清），拒绝执行高危工具：
 *     审批单置 executionState=FAILED + errorCode=APPROVAL_CONTEXT_LOST，
 *     reason 审计追加说明，绝不无权限注入执行删除。
 */
@Slf4j
@Service
public class HumanApprovalService {

    /** 审批单仓库 */
    private final ApprovalRepository repo;

    /** Agent 上下文持久化（Redis） */
    private final AgentContextService ctxService;

    /** 状态机 */
    private final AgentStateMachine stateMachine;

    /** 工具注册表（恢复执行时按名找高危工具） */
    private final ToolRegistry toolRegistry;

    /** 工具留痕 */
    private final TokenUsageRecorder recorder;

    /** 指标聚合 */
    private final MetricsService metrics;

    /** 坏例登记 */
    private final BadCaseService badCase;

    /** 会话服务（恢复/拒绝后写 assistant 消息） */
    private final SessionService sessionService;

    /** P4c：审批任务投递抽象（默认内存线程池；executor=mq 时为 RabbitMQ 投递器） */
    private final ApprovalTaskDispatcher dispatcher;

    /** P26：引擎恢复钩子（拒绝时释放 SpringAI 会话快照；无实现时为空列表） */
    private final List<AgentResumeHook> resumeHooks;

    /** JSON 序列化 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param repo        审批仓库
     * @param ctxService  Redis 上下文服务
     * @param stateMachine 状态机
     * @param toolRegistry 工具注册表
     * @param recorder    工具留痕
     * @param metrics     指标
     * @param badCase     坏例登记
     * @param sessionService 会话服务
     * @param dispatcher  P4c 审批任务投递器（async/mq 二选一条件装配）
     */
    public HumanApprovalService(ApprovalRepository repo,
                                AgentContextService ctxService,
                                AgentStateMachine stateMachine,
                                ToolRegistry toolRegistry,
                                TokenUsageRecorder recorder,
                                MetricsService metrics,
                                BadCaseService badCase,
                                SessionService sessionService,
                                ApprovalTaskDispatcher dispatcher,
                                 List<AgentResumeHook> resumeHooks) {
        this.repo = repo;
        this.ctxService = ctxService;
        this.stateMachine = stateMachine;
        this.toolRegistry = toolRegistry;
        this.recorder = recorder;
        this.metrics = metrics;
        this.badCase = badCase;
        this.sessionService = sessionService;
        this.dispatcher = dispatcher;
        this.resumeHooks = resumeHooks == null ? List.of() : resumeHooks;
    }

    /**
     * 创建审批单（Agent 判定高危工具时调用，状态机已先行挂起）。
     *
     * @param taskId      关联任务 ID（= traceId）
     * @param requesterId 申请人
     * @param action      工具名（如 delete_doc）
     * @param params      工具参数
     * @param target      人类可读操作目标
     * @param reason      申请理由（用户原始问题）
     * @return 已落库审批单
     */
    public ApprovalEntity createRequest(String taskId, String requesterId, String action,
                                       Map<String, Object> params, String target, String reason) {
        return createRequest(taskId, null, requesterId, action, params, target, reason);
    }

    /**
     * P30：创建审批单（带会话 ID）。工具调用审批与人工复核共用此入口。
     *
     * @param taskId     关联任务 ID（= traceId）
     * @param sessionId  关联会话 ID（可空）
     * @param requesterId 申请人
     * @param action     动作/工具名
     * @param params     参数
     * @param target     操作目标
     * @param reason     申请理由
     * @return 已落库审批单
     */
    public ApprovalEntity createRequest(String taskId, Long sessionId, String requesterId,
                                       String action, Map<String, Object> params,
                                       String target, String reason) {
        ApprovalEntity e = new ApprovalEntity();
        e.setTaskId(taskId);
        e.setSessionId(sessionId);
        e.setRequesterId(requesterId);
        e.setAction(action);
        try {
            e.setParams(params == null ? null : mapper.writeValueAsString(params));
        } catch (Exception ex) {
            e.setParams(String.valueOf(params));
        }
        e.setTarget(target);
        e.setReason(reason);
        e.setStatus("PENDING");
        e.setCreatedAt(LocalDateTime.now());
        e = repo.save(e);
        log.info("[HumanApprovalService] 审批单已创建 id={}, action={}, target={}, requester={}",
                e.getApprovalId(), action, target, requesterId);
        return e;
    }

    /**
     * 列出某用户的待审批单（GET /api/approvals/pending）。
     *
     * @param userId 申请人
     * @return PENDING 审批单列表
     */
    public List<ApprovalEntity> listPending(String userId) {
        return repo.findByRequesterIdAndStatusOrderByCreatedAtDesc(userId, "PENDING");
    }

    /**
     * P30：按申请人 + 状态筛选审批单（status 为空表示全部）。
     *
     * @param userId 申请人
     * @param status 状态（可空）
     * @return 审批单列表（创建时间倒序）
     */
    public List<ApprovalEntity> list(String userId, String status) {
        if (status == null || status.isBlank()) {
            return repo.findByRequesterIdOrderByCreatedAtDesc(userId);
        }
        return repo.findByRequesterIdAndStatusOrderByCreatedAtDesc(userId, status.trim().toUpperCase());
    }

    /**
     * P30：申请人修改 PENDING 审批单的理由/参数。
     *
     * @param approvalId 审批单 ID
     * @param requesterId 操作人（仅本人）
     * @param reason     新理由（可空）
     * @param params     新参数（可空）
     * @return 修改后的审批单
     */
    public ApprovalEntity updatePending(Long approvalId, String requesterId, String reason,
                                        Map<String, Object> params) {
        ApprovalEntity e = mustGet(approvalId);
        if (!requesterId.equals(e.getRequesterId())) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅申请人可修改审批单: " + approvalId);
        }
        if (!"PENDING".equals(e.getStatus())) {
            throw new BizException(ErrorCode.APPROVAL_STATE_CHANGED, "审批单当前状态: " + e.getStatus());
        }
        String newReason = reason == null || reason.isBlank() ? e.getReason() : reason;
        String newParams = e.getParams();
        if (params != null) {
            try {
                newParams = mapper.writeValueAsString(params);
            } catch (Exception ex) {
                throw new BizException(ErrorCode.BAD_REQUEST, "参数序列化失败: " + ex.getMessage());
            }
        }
        int updated = repo.updatePending(approvalId, newReason, newParams);
        if (updated == 0) {
            throw new BizException(ErrorCode.APPROVAL_STATE_CHANGED, "审批单状态已变化: " + approvalId);
        }
        e.setReason(newReason);
        e.setParams(newParams);
        log.info("[HumanApprovalService] 审批单已修改 id={}, requester={}", approvalId, requesterId);
        return e;
    }

    /**
     * P30：申请人撤销 PENDING 审批单（CAS 置 CANCELLED，不执行高危工具）。
     *
     * @param approvalId 审批单 ID
     * @param requesterId 申请人
     * @return 撤销后的审批单
     */
    public ApprovalEntity cancel(Long approvalId, String requesterId) {
        int cancelled = repo.casCancelPENDING(approvalId, requesterId, LocalDateTime.now());
        if (cancelled == 0) {
            ApprovalEntity e = mustGet(approvalId);
            if (!requesterId.equals(e.getRequesterId())) {
                throw new BizException(ErrorCode.FORBIDDEN, "仅申请人可撤销审批单: " + approvalId);
            }
            throw new BizException(ErrorCode.APPROVAL_STATE_CHANGED, "审批单当前状态: " + e.getStatus());
        }
        ApprovalEntity e = mustGet(approvalId);
        log.info("[HumanApprovalService] 审批单已撤销 id={}, requester={}", approvalId, requesterId);
        return e;
    }

    /**
     * P2 项4：批准——仅置位 + 投递异步执行，HTTP 立即返回。
     * ------------------------------------------------------------------------
     * 演示代码（Demo）：旧版在请求线程内同步执行高危工具；
     * 生产推荐写法（Prod）：多实例时把 approvalExecutor.execute 换成 MQ 投递，
     *   以 approval_id 为幂等键消费，结果经 WebSocket/站内信通知。
     *
     * @param approvalId 审批单 ID
     * @param approverId 审批人
     * @param note       审批备注（演示不使用，预留）
     * @return 受理结果（status=APPROVED, executionState=QUEUED；最终结果请轮询详情接口）
     */
    public ApprovalResult approve(Long approvalId, String approverId, String note) {
        long start = System.currentTimeMillis();
        ApprovalEntity e = mustGet(approvalId);
        requirePending(e);

        // ===== P1 项3：状态 CAS 抢锁（先抢锁，再投递异步执行）=====
        int claimed = repo.casResolvePENDING(approvalId, "APPROVED", approverId, LocalDateTime.now());
        if (claimed == 0) {
            throw new BizException(ErrorCode.APPROVAL_STATE_CHANGED, "approvalId=" + approvalId);
        }
        e.setStatus("APPROVED");
        e.setApproverId(approverId);
        e.setResolvedAt(LocalDateTime.now());

        // 置位为「已排队」，然后投递执行（不在请求线程执行高危工具）
        // P4c：投递方式由 dispatcher 抽象——默认内存线程池，executor=mq 时发 RabbitMQ 持久化消息
        repo.updateExecutionState(approvalId, "QUEUED", null, null, null);
        e.setExecutionState("QUEUED");
        dispatcher.dispatch(approvalId);

        long latencyMs = System.currentTimeMillis() - start;
        log.info("[HumanApprovalService] 审批通过已受理（异步执行）id={}, approver={}, latencyMs={}",
                approvalId, approverId, latencyMs);
        // 立即返回排队态；finalAnswer/error 由异步任务写库后经 GET /{id} 轮询获取
        return new ApprovalResult("APPROVED", "QUEUED", null, null, null,
                List.of(), Usage.EMPTY, latencyMs, e.getTaskId());
    }

    /**
     * P2 项4：审批详情（轮询 GET /api/approvals/{id}）。
     *
     * @param approvalId 审批单 ID
     * @return 审批单实体（含 executionState/finalAnswer/errorMessage/errorCode）
     */
    public ApprovalEntity getDetail(Long approvalId) {
        return mustGet(approvalId);
    }

    /**
     * 拒绝：WAITING_APPROVAL → FAILED，写一条 assistant 拒绝消息。
     *
     * @param approvalId 审批单 ID
     * @param approverId 审批人
     * @param reason      拒绝理由
     * @return 拒绝结果
     */
    public ApprovalResult reject(Long approvalId, String approverId, String reason) {
        ApprovalEntity e = mustGet(approvalId);
        requirePending(e);

        // ===== P1 项3：拒绝同样走状态 CAS（PENDING→REJECTED 原子抢锁）=====
        int claimed = repo.casResolvePENDING(approvalId, "REJECTED", approverId, LocalDateTime.now());
        if (claimed == 0) {
            throw new BizException(ErrorCode.APPROVAL_STATE_CHANGED, "approvalId=" + approvalId);
        }
        e.setStatus("REJECTED");
        e.setApproverId(approverId);
        e.setResolvedAt(LocalDateTime.now());

        AgentContext ctx = ctxService.load(e.getTaskId()).orElse(null);
        String reply = "该操作已被拒绝";
        if (reason != null && !reason.isBlank()) {
            reply = reply + "（理由：" + reason + "）";
        }
        if (ctx != null) {
            try {
                stateMachine.transition(ctx, AgentState.FAILED);
                ctxService.save(ctx);
                ctxService.delete(ctx.getTaskId());
                sessionService.appendMessage(ctx.getSessionId(), "assistant", reply, reply.length());
            } catch (Exception ex) {
                log.warn("[HumanApprovalService] 拒绝收敛失败: {}", ex.getMessage());
            }
        }
        // P26 门禁④：拒绝时释放 SpringAI 会话快照（PENDING_APPROVAL→REJECTED），避免悬挂
        for (AgentResumeHook hook : resumeHooks) {
            try {
                hook.onRejected(e, ctx);
            } catch (Exception ex) {
                log.warn("[HumanApprovalService] 拒绝钩子 {} 失败 id={}: {}",
                        hook.engine(), approvalId, ex.getMessage());
            }
        }
        log.info("[HumanApprovalService] 审批拒绝 id={}, approver={}, reason={}", approvalId, approverId, reason);
        return new ApprovalResult("REJECTED", null, reply, null, null,
                List.of(), Usage.EMPTY, 0L, e.getTaskId());
    }

    /**
     * 查审批单（不存在抛业务异常）。
     *
     * @param approvalId 审批单 ID
     * @return 审批单实体
     */
    private ApprovalEntity mustGet(Long approvalId) {
        return repo.findById(approvalId)
                .orElseThrow(() -> new BizException(ErrorCode.BAD_REQUEST, "审批单不存在: " + approvalId));
    }

    /**
     * 校验审批单处于 PENDING（重复/并发审批 fail-fast）。
     * P1 项3：非 PENDING 一律抛 APPROVAL_STATE_CHANGED（3003）。
     *
     * @param e 审批单
     */
    private void requirePending(ApprovalEntity e) {
        if (!"PENDING".equals(e.getStatus())) {
            throw new BizException(ErrorCode.APPROVAL_STATE_CHANGED,
                    "审批单当前状态: " + e.getStatus());
        }
    }

    /**
     * 解析审批单 params JSON 为参数 Map。
     *
     * @param raw 存储的 JSON 文本
     * @return 参数 Map（解析失败为空 Map）
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseParams(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return mapper.readValue(raw, Map.class);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    /**
     * 审批恢复结果（approve/reject 端点响应）。
     * P2 项4 扩展：新增 executionState/errorCode/errorMessage。
     *
     * @param status       APPROVED / REJECTED
     * @param executionState 异步执行状态（approve 受理时为 QUEUED；reject 为 null）
     * @param finalAnswer   结果答案（approve 异步执行后写库，经详情接口读取；reject 同步返回）
     * @param errorCode     失败业务错误码（如 APPROVAL_CONTEXT_LOST；正常为 null）
     * @param errorMessage   失败原因
     * @param agentSteps    执行步骤轨迹
     * @param tokens        token 用量
     * @param latencyMs     受理耗时
     * @param taskId        关联任务 ID
     */
    public record ApprovalResult(String status, String executionState, String finalAnswer,
                                 String errorCode, String errorMessage,
                                 List<ReActLoop.ReActStep> agentSteps,
                                 Usage tokens, long latencyMs, String taskId) {
    }
}
