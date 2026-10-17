package com.rag.gateway.approval;

import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/** local 模式：进程内直调 HumanApprovalService（聚合部署默认）。 */
@Component
@ConditionalOnProperty(name = "agent.call-mode", havingValue = "local", matchIfMissing = true)
public class LocalApprovalOpsPort implements ApprovalOpsPort {

    private final HumanApprovalService approvalService;

    public LocalApprovalOpsPort(HumanApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @Override
    public List<ApprovalDTO> pending(String userId) {
        return approvalService.listPending(userId).stream().map(ApprovalDTO::from).toList();
    }

    @Override
    public ApprovalDetailDTO detail(Long approvalId) {
        return ApprovalDetailDTO.from(approvalService.getDetail(approvalId));
    }

    @Override
    public HumanApprovalService.ApprovalResult approve(Long approvalId, String approver, String note) {
        return approvalService.approve(approvalId, approver, note);
    }

    @Override
    public HumanApprovalService.ApprovalResult reject(Long approvalId, String approver, String reason) {
        return approvalService.reject(approvalId, approver, reason);
    }
}
