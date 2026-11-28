package com.rag.gateway.approval;

import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.common.dto.request.ApprovalCreateRequest;
import com.rag.common.dto.request.ApprovalUpdateRequest;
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

    @Override
    public ApprovalDetailDTO create(String userId, String traceId, ApprovalCreateRequest req) {
        var e = approvalService.createRequest(traceId, req.getSessionId(), userId,
                req.getAction(), req.getParams(), req.getTarget(), req.getReason());
        return ApprovalDetailDTO.from(e);
    }

    @Override
    public List<ApprovalDTO> list(String userId, String status) {
        return approvalService.list(userId, status).stream().map(ApprovalDTO::from).toList();
    }

    @Override
    public ApprovalDetailDTO update(Long approvalId, String userId, ApprovalUpdateRequest req) {
        return ApprovalDetailDTO.from(
                approvalService.updatePending(approvalId, userId, req.getReason(), req.getParams()));
    }

    @Override
    public ApprovalDetailDTO cancel(Long approvalId, String userId) {
        return ApprovalDetailDTO.from(approvalService.cancel(approvalId, userId));
    }
}
