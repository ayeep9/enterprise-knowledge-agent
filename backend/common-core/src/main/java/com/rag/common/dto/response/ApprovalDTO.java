package com.rag.common.dto.response;

import com.rag.common.entity.ApprovalEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审批单 DTO（契约 §6 GET /api/approvals/pending 元素：
 * {approvalId, action, params, target, reason, status, requesterId, createdAt}）。
 */
@Data
public class ApprovalDTO {

    /** 审批单 ID */
    private Long approvalId;

    /** 关联任务 ID（traceId） */
    private String taskId;

    /** 关联会话 ID */
    private Long sessionId;

    /** 所属租户 */
    private String tenantId;

    /** 待审批动作（工具名） */
    private String action;

    /** 动作参数（JSON 文本） */
    private String params;

    /** 操作目标 */
    private String target;

    /** 申请理由 */
    private String reason;

    /** 状态 PENDING/APPROVED/REJECTED */
    private String status;

    /** 申请人 */
    private String requesterId;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /**
     * 实体 → DTO。
     *
     * @param e 审批单实体
     * @return DTO
     */
    public static ApprovalDTO from(ApprovalEntity e) {
        ApprovalDTO d = new ApprovalDTO();
        d.setApprovalId(e.getApprovalId());
        d.setTaskId(e.getTaskId());
        d.setSessionId(e.getSessionId());
        d.setTenantId(e.getTenantId());
        d.setAction(e.getAction());
        d.setParams(e.getParams());
        d.setTarget(e.getTarget());
        d.setReason(e.getReason());
        d.setStatus(e.getStatus());
        d.setRequesterId(e.getRequesterId());
        d.setCreatedAt(e.getCreatedAt());
        return d;
    }
}
