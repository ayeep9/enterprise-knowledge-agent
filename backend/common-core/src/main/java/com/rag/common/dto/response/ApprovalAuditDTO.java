package com.rag.common.dto.response;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审批审计记录（P30）：审批单每次状态变更的留痕，关联 sessionId 与 traceId。
 */
@Data
public class ApprovalAuditDTO {

    /** 审计记录 ID */
    private Long id;

    /** 租户 */
    private String tenantId;

    /** 审批单 ID */
    private Long approvalId;

    /** 关联会话（历史审批可能为空） */
    private Long sessionId;

    /** 关联链路 ID */
    private String traceId;

    /** 动作：CREATE/UPDATE/CANCEL/APPROVE/REJECT/CALLBACK */
    private String action;

    /** 操作人 */
    private String operator;

    /** 变更前状态 */
    private String fromStatus;

    /** 变更后状态 */
    private String toStatus;

    /** 备注 */
    private String note;

    /** 发生时间 */
    private LocalDateTime createdAt;
}
