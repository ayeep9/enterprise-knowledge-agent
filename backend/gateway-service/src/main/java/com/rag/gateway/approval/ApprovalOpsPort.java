package com.rag.gateway.approval;

import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.common.dto.request.ApprovalCreateRequest;
import com.rag.common.dto.request.ApprovalUpdateRequest;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;

import java.util.List;

/**
 * ============================================================================
 * P4-1 gateway 人工审批调用端口（agent.call-mode 切换点）
 * ----------------------------------------------------------------------------
 * local    ：进程内直调 HumanApprovalService（聚合部署）。
 * openfeign：经 Nacos 发现 rag-agent，调 /internal/approval/* 远程审批（18081）。
 * 幂等保持：approve/reject 的 CAS 状态机与 outbox 在 provider(agent) 侧原样执行。
 */
public interface ApprovalOpsPort {

    List<ApprovalDTO> pending(String userId);

    ApprovalDetailDTO detail(Long approvalId);

    HumanApprovalService.ApprovalResult approve(Long approvalId, String approver, String note);

    HumanApprovalService.ApprovalResult reject(Long approvalId, String approver, String reason);

    /** P30：创建审批单（工具调用审批/人工复核）。 */
    ApprovalDetailDTO create(String userId, String traceId, ApprovalCreateRequest req);

    /** P30：按申请人 + 状态查询审批单。 */
    List<ApprovalDTO> list(String userId, String status);

    /** P30：申请人修改 PENDING 审批单。 */
    ApprovalDetailDTO update(Long approvalId, String userId, ApprovalUpdateRequest req);

    /** P30：申请人撤销 PENDING 审批单。 */
    ApprovalDetailDTO cancel(Long approvalId, String userId);
}
