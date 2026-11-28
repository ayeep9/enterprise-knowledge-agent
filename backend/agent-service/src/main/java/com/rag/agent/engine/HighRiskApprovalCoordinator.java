package com.rag.agent.engine;

import com.rag.agent.service.agent.AgentContext;
import com.rag.agent.service.agent.AgentContextService;
import com.rag.agent.service.agent.AgentIntentPolicy;
import com.rag.agent.service.agent.AgentState;
import com.rag.agent.service.agent.AgentStateMachine;
import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.ReActLoop;
import com.rag.common.config.AgentProperties;
import com.rag.common.entity.ApprovalEntity;
import com.rag.common.llm.Usage;
import com.rag.common.repository.DocumentRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 高危挂起协调器 HighRiskApprovalCoordinator（P26 门禁④：SpringAI 侧 HITL）
 * ----------------------------------------------------------------------------
 * 触发时机：{@link AgentApprovalAspect} 在 SpringAI 引擎入口拦截到删除类请求。
 * 行为与自研 MainAgent.handleHighRisk 严格对齐（状态机、审批单、话术一致），
 * 额外多一步：把会话快照落 rag_agent_snapshot，供审批通过后续跑。
 *
 * 状态机：IDLE → RUNNING → TOOL_WAIT → WAITING_APPROVAL（挂起）。
 */
@Slf4j
@Component
public class HighRiskApprovalCoordinator {

    private final HumanApprovalService approvalService;
    private final AgentStateMachine stateMachine;
    private final AgentContextService ctxService;
    private final AgentSnapshotService snapshotService;
    private final DocumentRepository docRepo;
    private final AgentProperties props;

    public HighRiskApprovalCoordinator(HumanApprovalService approvalService,
                                       AgentStateMachine stateMachine,
                                       AgentContextService ctxService,
                                       AgentSnapshotService snapshotService,
                                       DocumentRepository docRepo,
                                       AgentProperties props) {
        this.approvalService = approvalService;
        this.stateMachine = stateMachine;
        this.ctxService = ctxService;
        this.snapshotService = snapshotService;
        this.docRepo = docRepo;
        this.props = props;
    }

    /**
     * 挂起一轮高危请求：落上下文 + 审批单 + 会话快照。
     *
     * @param traceId       任务 ID
     * @param sessionId     会话 ID
     * @param userId        用户 ID
     * @param query         用户问题
     * @param visibleDocIds 可见文档
     * @param engine        引擎标识
     * @return 挂起结果（approvalId 非空）
     */
    public MainAgent.MainAgentResult suspend(String traceId, Long sessionId, String userId,
                                             String query, Set<Long> visibleDocIds, String engine) {
        long start = System.currentTimeMillis();
        List<ReActLoop.ReActStep> steps = new ArrayList<>();

        AgentContext ctx = new AgentContext();
        ctx.setTaskId(traceId);
        ctx.setSessionId(sessionId);
        ctx.setUserId(userId);
        ctx.setOriginalQuery(query);
        ctx.setMaxSteps(props.getMaxSteps());
        ctx.setVisibleDocIds(visibleDocIds == null ? new ArrayList<>() : new ArrayList<>(visibleDocIds));
        stateMachine.transition(ctx, AgentState.RUNNING);
        ctx.setIntent("HIGH_RISK");
        steps.add(new ReActLoop.ReActStep("DECISION", new LinkedHashMap<>(Map.of(
                "intent", "HIGH_RISK", "reason", AgentIntentPolicy.intentReason("HIGH_RISK"),
                "engine", engine))));
        ctxService.save(ctx);

        // 1) 无法识别 docId：不创建审批单，明确报错收尾（杜绝 -1 误删）
        Long docId = AgentIntentPolicy.parseDeleteDocId(query);
        if (docId == null) {
            String reply = "高危操作解析失败：无法识别要删除的文档编号。"
                    + "请明确指定文档 ID（例如「删除文档 6」）。";
            steps.add(new ReActLoop.ReActStep("ANSWER",
                    Map.of("mode", "agent", "note", "docid-unresolved")));
            stateMachine.transition(ctx, AgentState.COMPLETED);
            ctxService.save(ctx);
            ctxService.delete(traceId);
            log.info("[AgentApproval] HIGH_RISK 未识别文档编号 engine={}, taskId={}", engine, traceId);
            return new MainAgent.MainAgentResult(reply, steps, Usage.EMPTY, null,
                    System.currentTimeMillis() - start);
        }

        // 2) 审批前确定性校验（DB 不可达不阻断，仅标注）
        boolean exists = true;
        try {
            exists = docRepo.existsById(docId);
        } catch (Exception e) {
            log.warn("[AgentApproval] 文档存在性查询失败，按存在处理: {}", e.getMessage());
        }
        String reason = query + (exists ? "" : "（注意：系统中未找到 docId=" + docId
                + " 的文档，审批后执行将报「文档不存在」，请核对编号）");

        // 3) RUNNING → TOOL_WAIT → WAITING_APPROVAL，落审批单
        stateMachine.transition(ctx, AgentState.TOOL_WAIT);
        ApprovalEntity approval = approvalService.createRequest(
                ctx.getTaskId(), ctx.getSessionId(), ctx.getUserId(), "delete_doc",
                Map.of("docId", docId), "doc#" + docId, reason);
        stateMachine.transition(ctx, AgentState.WAITING_APPROVAL);
        ctxService.save(ctx);

        // 4) 会话快照：审批期间挂起，通过后据此续跑
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(AgentSnapshotService.message("user", query));
        snapshotService.savePending(traceId, sessionId, userId, engine, query, messages,
                "delete_doc", Map.of("docId", docId), approval.getApprovalId());

        String reply = "高危操作需人工审批：删除文档 docId=" + docId
                + "（将永久删除其切片、原文件、权限与元数据，不可恢复）。"
                + "审批编号 " + approval.getApprovalId()
                + "，管理员审批后调用 POST /api/approvals/" + approval.getApprovalId() + "/approve 恢复执行。";
        steps.add(new ReActLoop.ReActStep("ANSWER",
                Map.of("mode", "agent", "note", "approval-pending",
                        "approvalId", approval.getApprovalId())));
        log.info("[AgentApproval] 挂起 approvalId={}, engine={}, taskId={}, docId={}, exists={}",
                approval.getApprovalId(), engine, traceId, docId, exists);
        return new MainAgent.MainAgentResult(reply, steps, Usage.EMPTY,
                approval.getApprovalId(), System.currentTimeMillis() - start);
    }
}
