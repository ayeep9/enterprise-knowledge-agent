package com.rag.agent.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.engine.AgentResumeHook;
import com.rag.agent.engine.SpringAiAlibabaAgentEngine;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.ApprovalEntity;
import com.rag.common.lock.LockService;
import com.rag.common.repository.ApprovalRepository;
import com.rag.common.obs.BadCaseService;
import com.rag.common.obs.MetricsService;
import com.rag.common.obs.TokenUsageRecorder;
import com.rag.common.session.SessionService;
import com.rag.rag.tool.Tool;
import com.rag.rag.tool.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ============================================================================
 * 审批高危工具执行服务 ApprovalExecutionService（P4c：共享执行逻辑单一来源）
 * ----------------------------------------------------------------------------
 * 从 HumanApprovalService.runApprovedTask 提炼而来，供两条投递路径共用：
 *   - @Async 内存线程池（AsyncApprovalTaskDispatcher）
 *   - RabbitMQ 消费者（ApprovalMqConsumer）
 * 两条路径都只调用本服务 {@link #execute(Long)}，执行逻辑只有一份，杜绝双实现漂移。
 *
 * 状态机/纪律（与 P2 项4/项7 完全对齐，未改）：
 *   1) 重载审批单 + 执行前复核：必须 status=APPROVED 且 executionState=QUEUED，否则幂等跳过；
 *   2) RUNNING → 从 Redis 重载 AgentContext（绝不依赖调用线程 ThreadLocal）；
 *   3) ctx=null → 拒绝执行，FAILED + APPROVAL_CONTEXT_LOST + reason 审计 + bad case；
 *   4) 执行高危工具（__userId 来自上下文）→ 收敛 COMPLETED/FAILED，写会话、清 Redis；
 *   5) 终态落库 SUCCEEDED/FAILED，供轮询 GET /api/approvals/{id} 读取。
 *
 * 幂等保证：步骤 1 的「非 QUEUED 即跳过」同时是 MQ 至少一次投递下的幂等键
 *   （重复投递/多实例竞争消费时，只有第一个能推进 RUNNING，其余直接返回，绝不重复删文档）。
 */
@Slf4j
@Service
public class ApprovalExecutionService {

    /** 审批单仓库 */
    private final ApprovalRepository repo;

    /** Agent 上下文持久化（Redis） */
    private final AgentContextService ctxService;

    /** 状态机 */
    private final AgentStateMachine stateMachine;

    /** 工具注册表（按名找高危工具） */
    private final ToolRegistry toolRegistry;

    /** 工具留痕 */
    private final TokenUsageRecorder recorder;

    /** 指标聚合 */
    private final MetricsService metrics;

    /** 坏例登记 */
    private final BadCaseService badCase;

    /** 会话服务（执行后写 assistant 消息） */
    private final SessionService sessionService;

    /** P3 分布式锁：按审批单互斥，防多实例/重复消息并发执行高危工具 */
    private final LockService lockService;

    /** P26：引擎恢复钩子（SpringAI 主线执行完工具后用会话快照续跑；自研引擎不注册时为空列表） */
    private final List<AgentResumeHook> resumeHooks;

    /** JSON 序列化 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param repo           审批仓库
     * @param ctxService     Redis 上下文服务
     * @param stateMachine   Agent 状态机
     * @param toolRegistry   工具注册表
     * @param recorder       工具留痕
     * @param metrics        指标
     * @param badCase        坏例登记
     * @param sessionService 会话服务
     */
    public ApprovalExecutionService(ApprovalRepository repo,
                                   AgentContextService ctxService,
                                   AgentStateMachine stateMachine,
                                   ToolRegistry toolRegistry,
                                   TokenUsageRecorder recorder,
                                   MetricsService metrics,
                                   BadCaseService badCase,
                                   SessionService sessionService,
                                   LockService lockService,
                                   List<AgentResumeHook> resumeHooks) {
        this.repo = repo;
        this.ctxService = ctxService;
        this.stateMachine = stateMachine;
        this.toolRegistry = toolRegistry;
        this.recorder = recorder;
        this.metrics = metrics;
        this.badCase = badCase;
        this.sessionService = sessionService;
        this.lockService = lockService;
        this.resumeHooks = resumeHooks == null ? List.of() : resumeHooks;
    }

    /**
     * 执行一条已受理的高危工具审批任务（@Async 线程池与 MQ 消费者共用入口）。
     * ------------------------------------------------------------------------
     * 注意：本方法自身已把「工具执行异常」收敛为 DB 终态（不抛出）；只有基础设施级异常
     *   （如 Redis 不可用导致 load 抛错）才会上抛——MQ 路径据此触发有限重试，最终进 DLQ 留痕。
     *
     * @param approvalId 审批单 ID
     */
    public void execute(Long approvalId) {
        // P3：分布式锁 rag:lock:approval:{id}，与 approval_id 幂等双保险。
        // 锁获取失败 = 已有实例在执行/重复消息，绝不重复触发高危工具（副作用不重试）。
        String key = "rag:lock:approval:" + approvalId;
        boolean ran = lockService.runWithLock(key, java.time.Duration.ofMinutes(5), () -> doExecute(approvalId));
        if (!ran) {
            log.warn("[ApprovalExecutionService] 未抢到审批执行锁 id={}，跳过（防多实例重复执行高危工具）", approvalId);
        }
    }

    /**
     * 真正的审批执行逻辑（原 execute 主体）。
     */
    private void doExecute(Long approvalId) {
        // 1) 重新加载审批单 + 执行前复核（幂等键：仅 QUEUED 才执行）
        ApprovalEntity e = repo.findById(approvalId).orElse(null);
        if (e == null || !"APPROVED".equals(e.getStatus()) || !"QUEUED".equals(e.getExecutionState())) {
            // 重复投递/多实例竞争/状态漂移：直接跳过，绝不重复执行高危工具
            log.warn("[ApprovalExecutionService] 跳过执行 id={}: 非 APPROVED+QUEUED（status={}, execState={}）",
                    approvalId, e == null ? null : e.getStatus(), e == null ? null : e.getExecutionState());
            return;
        }
        repo.updateExecutionState(approvalId, "RUNNING", null, null, null);

        // 2) 重载上下文（禁止依赖调用线程 ThreadLocal）
        AgentContext ctx = ctxService.load(e.getTaskId()).orElse(null);
        Map<String, Object> args = parseParams(e.getParams());

        // ===== P2 项7：上下文丢失兜底 —— 拒绝执行高危工具 =====
        if (ctx == null) {
            String lostMsg = ErrorCode.APPROVAL_CONTEXT_LOST.getMessage();
            repo.updateExecutionState(approvalId, "FAILED", null, lostMsg,
                    ErrorCode.APPROVAL_CONTEXT_LOST.name());
            String newReason = (e.getReason() == null ? "" : e.getReason())
                    + " | [上下文丢失] " + lostMsg;
            repo.updateReason(approvalId, newReason);
            badCase.recordToolError(e.getReason(), "审批通过但任务上下文丢失，拒绝执行: " + lostMsg);
            log.warn("[ApprovalExecutionService] 上下文丢失，拒绝执行高危工具 id={}, taskId={}",
                    approvalId, e.getTaskId());
            return;
        }

        // 3) 上下文在：恢复状态机 WAITING_APPROVAL→RUNNING，注入 __userId（来自上下文，不信任模型）
        List<ReActLoop.ReActStep> steps = new ArrayList<>();
        boolean execOk = true;
        String execError = null;
        String finalAnswer;
        try {
            stateMachine.transition(ctx, AgentState.RUNNING);
            args.put("__userId", ctx.getUserId());

            Tool tool = toolRegistry.get(e.getAction()).orElse(null);
            if (tool == null) {
                throw new BizException(ErrorCode.CHAT_FAILED, "工具不存在: " + e.getAction());
            }
            steps.add(new ReActLoop.ReActStep("TOOL_CALL",
                    Map.of("tool", e.getAction(), "input", new LinkedHashMap<>(args))));
            long t0 = System.currentTimeMillis();
            String output = tool.execute(args);
            long latency = System.currentTimeMillis() - t0;
            metrics.recordToolCall();
            recorder.record(e.getTaskId(), ctx.getSessionId(),
                    e.getAction(), args, output, latency);
            steps.add(new ReActLoop.ReActStep("TOOL_RESULT",
                    Map.of("tool", e.getAction(),
                            "outputSummary", output.length() > 200 ? output.substring(0, 200) + "…" : output)));
            finalAnswer = "高危操作已执行完成：" + e.getTarget() + "。" + output;
            // ===== P26 门禁④：SpringAI 主线续跑（快照 + 工具结果 → 最终答案）=====
            // 自研链路无快照，钩子返回 empty，finalAnswer 保持原有执行话术（行为零变更）。
            String resumed = resumeWithHooks(e, ctx, output);
            if (resumed != null && !resumed.isBlank()) {
                finalAnswer = resumed;
                steps.add(new ReActLoop.ReActStep("RESUME",
                        Map.of("engine", SpringAiAlibabaAgentEngine.ENGINE,
                                "approvalId", approvalId)));
                log.info("[ApprovalExecutionService] SpringAI 续跑完成 id={}", approvalId);
            }
        } catch (Exception ex) {
            execOk = false;
            execError = ex.getMessage();
            log.warn("[ApprovalExecutionService] 高危工具执行失败 id={}: {}", approvalId, ex.getMessage());
            badCase.recordToolError(e.getReason(), "高危工具执行失败: " + ex.getMessage());
            finalAnswer = "审批通过但执行失败：" + ex.getMessage();
            steps.add(new ReActLoop.ReActStep("TOOL_RESULT",
                    Map.of("tool", e.getAction(), "error", ex.getMessage())));
        }

        // 4) 终态收敛：成功 COMPLETED / 失败 FAILED，写会话 + 清 Redis
        try {
            stateMachine.transition(ctx, execOk ? AgentState.COMPLETED : AgentState.FAILED);
            ctxService.save(ctx);
            ctxService.delete(ctx.getTaskId());
            sessionService.appendMessage(ctx.getSessionId(), "assistant", finalAnswer,
                    finalAnswer.length());
        } catch (Exception ex) {
            log.warn("[ApprovalExecutionService] 终态收敛失败: {}", ex.getMessage());
        }

        // 5) 落执行状态 + 结果信息（供轮询接口读取）
        if (execOk) {
            repo.updateExecutionState(approvalId, "SUCCEEDED", finalAnswer, null, null);
        } else {
            repo.updateExecutionState(approvalId, "FAILED", null, execError,
                    ErrorCode.CHAT_FAILED.name());
            String newReason = (e.getReason() == null ? "" : e.getReason()) + " | [执行失败] " + execError;
            repo.updateReason(approvalId, newReason);
        }
        log.info("[ApprovalExecutionService] 执行结束 id={}, ok={}", approvalId, execOk);
    }

    /**
     * P26：依次询问引擎恢复钩子，第一个接管的返回值即为最终答案。
     * ------------------------------------------------------------------
     * 钩子内部已做快照 CAS 幂等与异常收敛；此处再兜一层，确保续跑失败
     * 绝不影响「高危工具已执行成功」这一事实的落库（保留原执行话术）。
     *
     * @param approval   审批单
     * @param ctx        Agent 上下文
     * @param toolOutput 工具输出
     * @return 续跑答案；null 表示无引擎接管
     */
    private String resumeWithHooks(ApprovalEntity approval, AgentContext ctx, String toolOutput) {
        for (AgentResumeHook hook : resumeHooks) {
            try {
                Optional<String> answer = hook.onApproved(approval, ctx, toolOutput);
                if (answer != null && answer.isPresent()) {
                    return answer.get();
                }
            } catch (Exception ex) {
                log.warn("[ApprovalExecutionService] 引擎续跑钩子 {} 失败 id={}: {}",
                        hook.engine(), approval.getApprovalId(), ex.getMessage());
            }
        }
        return null;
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
}
