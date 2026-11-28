package com.rag.common.dto.response;

import com.rag.common.entity.ApprovalEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 审批详情 DTO（P2 项4：GET /api/approvals/{id} 轮询）
 * ----------------------------------------------------------------------------
 * 在列表 DTO 基础上，额外暴露异步执行状态机字段，供前端轮询：
 *   executionState：QUEUED/RUNNING/SUCCEEDED/FAILED
 *   finalAnswer    ：执行成功后的最终答案
 *   errorMessage/errorCode：执行失败原因与业务错误码（如 APPROVAL_CONTEXT_LOST）
 */
@Data
public class ApprovalDetailDTO {

    /** 审批单 ID */
    private Long approvalId;

    /** 关联任务 ID */
    private String taskId;

    /** 关联会话 ID */
    private Long sessionId;

    /** 所属租户（RBAC 跨租户校验用） */
    private String tenantId;

    /** 待审批动作（工具名） */
    private String action;

    /** 动作参数（JSON 文本） */
    private String params;

    /** 操作目标 */
    private String target;

    /** 申请理由（执行失败时会追加审计说明） */
    private String reason;

    /** 审批状态 PENDING/APPROVED/REJECTED */
    private String status;

    /** P2 项4：异步执行状态 QUEUED/RUNNING/SUCCEEDED/FAILED */
    private String executionState;

    /** 执行成功后的最终答案 */
    private String finalAnswer;

    /** 执行失败原因 */
    private String errorMessage;

    /** 失败业务错误码（如 APPROVAL_CONTEXT_LOST） */
    private String errorCode;

    /** 申请人 */
    private String requesterId;

    /** 审批人 */
    private String approverId;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /** 处理时间 */
    private LocalDateTime resolvedAt;

    /**
     * 实体 → 详情 DTO。
     *
     * @param e 审批单实体
     * @return 详情 DTO
     */
    public static ApprovalDetailDTO from(ApprovalEntity e) {
        ApprovalDetailDTO d = new ApprovalDetailDTO();
        d.setApprovalId(e.getApprovalId());
        d.setTaskId(e.getTaskId());
        d.setSessionId(e.getSessionId());
        d.setTenantId(e.getTenantId());
        d.setAction(e.getAction());
        d.setParams(e.getParams());
        d.setTarget(e.getTarget());
        d.setReason(e.getReason());
        d.setStatus(e.getStatus());
        d.setExecutionState(e.getExecutionState());
        d.setFinalAnswer(e.getFinalAnswer());
        d.setErrorMessage(e.getErrorMessage());
        d.setErrorCode(e.getErrorCode());
        d.setRequesterId(e.getRequesterId());
        d.setApproverId(e.getApproverId());
        d.setCreatedAt(e.getCreatedAt());
        d.setResolvedAt(e.getResolvedAt());
        return d;
    }
}
