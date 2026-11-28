package com.rag.gateway.controller;

import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.dto.request.ApprovalCallbackRequest;
import com.rag.common.dto.request.ApprovalCreateRequest;
import com.rag.common.dto.request.ApprovalUpdateRequest;
import com.rag.common.dto.request.ApproveRequest;
import com.rag.common.dto.request.RejectRequest;
import com.rag.common.dto.response.ApprovalAuditDTO;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.gateway.approval.ApprovalAuditService;
import com.rag.gateway.approval.ApprovalOpsPort;
import com.rag.gateway.approval.ApprovalPermission;
import com.rag.gateway.approval.ApprovalPermissionAspect;
import com.rag.gateway.approval.ApprovalTenantProbe;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * ============================================================================
 * 人工审批控制器（/api/approvals/*；P30 补齐业务路由）
 * ----------------------------------------------------------------------------
 * 端点：
 *   GET    /api/approvals                审批单列表（?status=PENDING/APPROVED/REJECTED/CANCELLED）
 *   POST   /api/approvals                创建审批单（工具调用审批 / 人工复核）
 *   GET    /api/approvals/pending        当前用户待审批列表
 *   GET    /api/approvals/{id}           详情（轮询异步执行结果）
 *   PUT    /api/approvals/{id}           申请人修改 PENDING 审批单
 *   DELETE /api/approvals/{id}           申请人撤销 PENDING 审批单（状态 CANCELLED）
 *   POST   /api/approvals/{id}/approve   批准并恢复任务（CAS + 异步执行）
 *   POST   /api/approvals/{id}/reject    拒绝并恢复任务
 *   POST   /api/approvals/{id}/callback  审批回调（decision=APPROVED/REJECTED）
 *   GET    /api/approvals/{id}/audit     审批审计流水
 *
 * 鉴权：登录用户沿用 X-Auth-Token；审批写操作要求管理员（@ApprovalPermission），
 * 记录级归属校验在方法内按 tenantId/requesterId 执行，越权返回 403。
 * 审计：状态变更同步写 approval_audit（含 sessionId/traceId），由 rag.approval 开关控制。
 * ============================================================================
 */
@Slf4j
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    /** 审批调用端口（local HumanApprovalService / openfeign 远程 rag-agent 18081）。 */
    private final ApprovalOpsPort approvalOps;

    /** 审批审计。 */
    private final ApprovalAuditService audit;

    /** 记录级归属校验。 */
    private final ApprovalPermissionAspect access;

    /** 租户探针：租户过滤查询前先判 403。 */
    private final ApprovalTenantProbe tenantProbe;

    /**
     * Spring 构造注入。
     *
     * @param approvalOps 审批调用端口
     * @param audit       审计服务
     * @param access      归属校验切面
     * @param tenantProbe 租户探针
     */
    public ApprovalController(ApprovalOpsPort approvalOps, ApprovalAuditService audit,
                              ApprovalPermissionAspect access, ApprovalTenantProbe tenantProbe) {
        this.approvalOps = approvalOps;
        this.audit = audit;
        this.access = access;
        this.tenantProbe = tenantProbe;
    }

    /**
     * 审批单列表（按申请人 + 可选状态）。
     *
     * @param status 状态过滤，可空
     * @return 审批单
     */
    @GetMapping
    public ApiResponse<List<ApprovalDTO>> list(@RequestParam(required = false) String status) {
        return ApiResponse.ok(approvalOps.list(UserContext.currentUserId(), status));
    }

    /**
     * 待审批单列表（申请人 = 当前认证用户）。
     *
     * @return PENDING 审批单
     */
    @GetMapping("/pending")
    public ApiResponse<List<ApprovalDTO>> pending() {
        return ApiResponse.ok(approvalOps.pending(UserContext.currentUserId()));
    }

    /**
     * 创建审批单（工具调用审批 / 人工复核）。
     *
     * @param req 创建参数
     * @return 审批详情
     */
    @PostMapping
    public ApiResponse<ApprovalDetailDTO> create(@RequestBody ApprovalCreateRequest req) {
        String uid = UserContext.currentUserId();
        String traceId = MDC.get("traceId");
        ApprovalDetailDTO detail = approvalOps.create(uid, traceId, req);
        audit.record(detail.getApprovalId(), detail.getSessionId(), traceId,
                "CREATE", null, detail.getStatus(), req.getReason(), uid);
        return ApiResponse.ok(detail);
    }

    /**
     * 审批详情（轮询异步执行结果）。
     *
     * @param approvalId 审批单 ID
     * @return 审批详情
     */
    @GetMapping("/{approvalId}")
    public ApiResponse<ApprovalDetailDTO> detail(@PathVariable Long approvalId) {
        access.assertTenant(tenantProbe.tenantOf(approvalId));
        ApprovalDetailDTO detail = approvalOps.detail(approvalId);
        access.assertRecordAccess(detail.getTenantId(), detail.getRequesterId(),
                ApprovalPermission.Mode.REQUESTER);
        return ApiResponse.ok(detail);
    }

    /**
     * 申请人修改 PENDING 审批单（仅理由/参数）。
     *
     * @param approvalId 审批单 ID
     * @param req        修改参数
     * @return 审批详情
     */
    @PutMapping("/{approvalId}")
    public ApiResponse<ApprovalDetailDTO> update(@PathVariable Long approvalId,
                                                 @RequestBody ApprovalUpdateRequest req) {
        access.assertTenant(tenantProbe.tenantOf(approvalId));
        ApprovalDetailDTO before = approvalOps.detail(approvalId);
        access.assertRecordAccess(before.getTenantId(), before.getRequesterId(),
                ApprovalPermission.Mode.REQUESTER);
        String uid = UserContext.currentUserId();
        ApprovalDetailDTO detail = approvalOps.update(approvalId, uid, req);
        audit.record(approvalId, detail.getSessionId(), null, "UPDATE",
                before.getStatus(), detail.getStatus(), req.getReason(), uid);
        return ApiResponse.ok(detail);
    }

    /**
     * 申请人撤销 PENDING 审批单（状态置 CANCELLED，保留记录）。
     *
     * @param approvalId 审批单 ID
     * @return 审批详情
     */
    @DeleteMapping("/{approvalId}")
    public ApiResponse<ApprovalDetailDTO> cancel(@PathVariable Long approvalId) {
        access.assertTenant(tenantProbe.tenantOf(approvalId));
        ApprovalDetailDTO before = approvalOps.detail(approvalId);
        access.assertRecordAccess(before.getTenantId(), before.getRequesterId(),
                ApprovalPermission.Mode.REQUESTER);
        String uid = UserContext.currentUserId();
        ApprovalDetailDTO detail = approvalOps.cancel(approvalId, uid);
        audit.record(approvalId, detail.getSessionId(), null, "CANCEL",
                before.getStatus(), detail.getStatus(), "申请人撤销", uid);
        return ApiResponse.ok(detail);
    }

    /**
     * 批准：恢复挂起任务并执行高危工具。
     *
     * @param approvalId 审批单 ID
     * @param req        {note?}
     * @return {status:"APPROVED", finalAnswer, agentSteps, tokens, latencyMs, taskId}
     */
    @ApprovalPermission(ApprovalPermission.Mode.ADMIN)
    @PostMapping("/{approvalId}/approve")
    public ApiResponse<HumanApprovalService.ApprovalResult> approve(
            @PathVariable Long approvalId,
            @RequestBody(required = false) ApproveRequest req) {
        access.assertTenant(tenantProbe.tenantOf(approvalId));
        ApprovalDetailDTO before = approvalOps.detail(approvalId);
        String approver = UserContext.currentUserId();
        String note = req == null ? null : req.getNote();
        HumanApprovalService.ApprovalResult result = approvalOps.approve(approvalId, approver, note);
        audit.record(approvalId, before.getSessionId(), before.getTaskId(), "APPROVE",
                before.getStatus(), "APPROVED", note, approver);
        return ApiResponse.ok(result);
    }

    /**
     * 拒绝：任务置 FAILED，写一条 assistant 拒绝消息。
     *
     * @param approvalId 审批单 ID
     * @param req        {reason}
     * @return {status:"REJECTED"}
     */
    @ApprovalPermission(ApprovalPermission.Mode.ADMIN)
    @PostMapping("/{approvalId}/reject")
    public ApiResponse<HumanApprovalService.ApprovalResult> reject(
            @PathVariable Long approvalId,
            @RequestBody RejectRequest req) {
        access.assertTenant(tenantProbe.tenantOf(approvalId));
        ApprovalDetailDTO before = approvalOps.detail(approvalId);
        String approver = UserContext.currentUserId();
        HumanApprovalService.ApprovalResult result = approvalOps.reject(approvalId, approver, req.getReason());
        audit.record(approvalId, before.getSessionId(), before.getTaskId(), "REJECT",
                before.getStatus(), "REJECTED", req.getReason(), approver);
        return ApiResponse.ok(result);
    }

    /**
     * 审批回调：外部审批系统回传结果（APPROVED/REJECTED），语义等价 approve/reject。
     *
     * @param approvalId 审批单 ID
     * @param req        {decision, comment}
     * @return 审批执行结果
     */
    @ApprovalPermission(ApprovalPermission.Mode.ADMIN)
    @PostMapping("/{approvalId}/callback")
    public ApiResponse<HumanApprovalService.ApprovalResult> callback(
            @PathVariable Long approvalId,
            @RequestBody ApprovalCallbackRequest req) {
        String decision = req.getDecision() == null ? "" : req.getDecision().trim().toUpperCase();
        if (!"APPROVED".equals(decision) && !"REJECTED".equals(decision)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "decision 仅支持 APPROVED / REJECTED");
        }
        access.assertTenant(tenantProbe.tenantOf(approvalId));
        ApprovalDetailDTO before = approvalOps.detail(approvalId);
        String operator = UserContext.currentUserId();
        HumanApprovalService.ApprovalResult result = "APPROVED".equals(decision)
                ? approvalOps.approve(approvalId, operator, req.getComment())
                : approvalOps.reject(approvalId, operator, req.getComment());
        audit.record(approvalId, before.getSessionId(), before.getTaskId(), "CALLBACK",
                before.getStatus(), decision, req.getComment(), operator);
        return ApiResponse.ok(result);
    }

    /**
     * 审批审计流水（按审批单，时间正序）。
     *
     * @param approvalId 审批单 ID
     * @return 审计记录
     */
    @GetMapping("/{approvalId}/audit")
    public ApiResponse<List<ApprovalAuditDTO>> audit(@PathVariable Long approvalId) {
        access.assertTenant(tenantProbe.tenantOf(approvalId));
        ApprovalDetailDTO detail = approvalOps.detail(approvalId);
        access.assertRecordAccess(detail.getTenantId(), detail.getRequesterId(),
                ApprovalPermission.Mode.REQUESTER);
        return ApiResponse.ok(audit.list(approvalId));
    }
}
