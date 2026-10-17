package com.rag.gateway.controller;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.common.dto.request.ApproveRequest;
import com.rag.common.dto.request.RejectRequest;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.gateway.approval.ApprovalOpsPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * ============================================================================
 * 人工审批控制器（契约 §6：/api/approvals/*；P1 项1+项3）
 * ----------------------------------------------------------------------------
 * 端点：
 *   GET  /api/approvals/pending        待审批单列表（P1 项1：不再带 ?userId=，
 *                                      申请人从认证上下文解析）
 *   POST /api/approvals/{id}/approve   批准并恢复任务（P1 项3：状态 CAS 防并发重复通过）
 *   POST /api/approvals/{id}/reject    拒绝（同样走 CAS）
 *
 * 鉴权：与普通 chat 同一套（X-Auth-Token 优先，@Deprecated X-User-Id 回退）。
 */
@Slf4j
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    /** 审批调用端口（P4-1：local HumanApprovalService / openfeign 远程 rag-agent 18081） */
    private final ApprovalOpsPort approvalOps;

    /**
     * Spring 构造注入。
     *
     * @param approvalOps 审批调用端口
     */
    public ApprovalController(ApprovalOpsPort approvalOps) {
        this.approvalOps = approvalOps;
    }

    /**
     * 待审批单列表（P1 项1：申请人 = 当前认证用户，不再接受 ?userId=）。
     *
     * @return PENDING 审批单
     */
    @GetMapping("/pending")
    public ApiResponse<List<ApprovalDTO>> pending() {
        String uid = UserContext.currentUserId();
        return ApiResponse.ok(approvalOps.pending(uid));
    }

    /**
     * P2 项4：审批详情（轮询异步执行结果）。
     * ------------------------------------------------------------------------
     * approve 受理后立即返回 QUEUED，前端轮询本接口直到 executionState 变为
     * SUCCEEDED（读 finalAnswer）或 FAILED（读 errorMessage/errorCode）。
     *
     * @param approvalId 审批单 ID
     * @return 审批详情（含 executionState/finalAnswer/errorMessage/errorCode）
     */
    @GetMapping("/{approvalId}")
    public ApiResponse<ApprovalDetailDTO> detail(@PathVariable Long approvalId) {
        return ApiResponse.ok(approvalOps.detail(approvalId));
    }

    /**
     * 批准：恢复挂起任务并同步执行高危工具。
     *
     * @param approvalId 审批单 ID
     * @param req         {note?}（userId 字段 @Deprecated 忽略，审批人取认证上下文）
     * @return {status:"APPROVED", finalAnswer, agentSteps, tokens, latencyMs, taskId}
     */
    @PostMapping("/{approvalId}/approve")
    public ApiResponse<HumanApprovalService.ApprovalResult> approve(
            @PathVariable Long approvalId,
            @RequestBody(required = false) ApproveRequest req) {
        // P1 项1：审批人 = 认证上下文用户；body 里的 userId 一律忽略
        String approver = UserContext.currentUserId();
        String note = req == null ? null : req.getNote();
        return ApiResponse.ok(approvalOps.approve(approvalId, approver, note));
    }

    /**
     * 拒绝：任务置 FAILED，写一条 assistant 拒绝消息。
     *
     * @param approvalId 审批单 ID
     * @param req         {reason}（userId 字段 @Deprecated 忽略）
     * @return {status:"REJECTED"}
     */
    @PostMapping("/{approvalId}/reject")
    public ApiResponse<HumanApprovalService.ApprovalResult> reject(
            @PathVariable Long approvalId,
            @RequestBody RejectRequest req) {
        // P1 项1：审批人 = 认证上下文用户；body 里的 userId 一律忽略
        String approver = UserContext.currentUserId();
        return ApiResponse.ok(approvalOps.reject(approvalId, approver, req.getReason()));
    }
}
