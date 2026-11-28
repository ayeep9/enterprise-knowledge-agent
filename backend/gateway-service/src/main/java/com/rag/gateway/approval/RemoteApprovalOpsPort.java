package com.rag.gateway.approval;

import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.common.dto.request.ApprovalCreateRequest;
import com.rag.common.dto.request.ApprovalUpdateRequest;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import com.rag.gateway.feign.AgentFeignClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/** openfeign 模式：gateway → rag-agent(18081) /internal/approval/* 远程审批。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.call-mode", havingValue = "openfeign")
public class RemoteApprovalOpsPort implements ApprovalOpsPort {

    private final AgentFeignClient feign;

    public RemoteApprovalOpsPort(AgentFeignClient feign) {
        this.feign = feign;
    }

    @Override
    public List<ApprovalDTO> pending(String userId) {
        return feign.pending(userId);
    }

    @Override
    public ApprovalDetailDTO detail(Long approvalId) {
        return feign.detail(approvalId);
    }

    @Override
    public HumanApprovalService.ApprovalResult approve(Long approvalId, String approver, String note) {
        log.info("[RemoteApprovalOpsPort] gateway→rag-agent /internal/approval/{}/approve", approvalId);
        return feign.approve(approvalId, approver, note);
    }

    @Override
    public HumanApprovalService.ApprovalResult reject(Long approvalId, String approver, String reason) {
        log.info("[RemoteApprovalOpsPort] gateway→rag-agent /internal/approval/{}/reject", approvalId);
        return feign.reject(approvalId, approver, reason);
    }

    @Override
    public ApprovalDetailDTO create(String userId, String traceId, ApprovalCreateRequest req) {
        return feign.createApproval(userId, traceId, req);
    }

    @Override
    public List<ApprovalDTO> list(String userId, String status) {
        return feign.listApprovals(userId, status);
    }

    @Override
    public ApprovalDetailDTO update(Long approvalId, String userId, ApprovalUpdateRequest req) {
        return feign.updateApproval(approvalId, userId, req);
    }

    @Override
    public ApprovalDetailDTO cancel(Long approvalId, String userId) {
        return feign.cancelApproval(approvalId, userId);
    }
}
