package com.rag.gateway.feign;

import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.agent.service.agent.MainAgent;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P5-B gateway→agent Feign 熔断降级实现（fallback）
 * ----------------------------------------------------------------------------
 * agent 不可用/熔断打开时，Sentinel(feign.sentinel.enabled=true) 走本 fallback，
 * 返回标准化降级报文，不向客户端抛 5xx。恢复后熔断半开→关闭，自动切回正常调用。
 */
@Component
public class AgentFeignFallback implements AgentFeignClient {

    @Override
    public MainAgent.MainAgentResult chat(Map<String, Object> body) {
        return new MainAgent.MainAgentResult(
                "服务暂时不可用：主代理熔断降级，请稍后重试",
                List.of(), null, null, 0L);
    }
    @Override
    public List<ApprovalDTO> pending(String userId) {
        return List.of(); // 待审批列表降级返回空（不阻塞）
    }
    @Override
    public ApprovalDetailDTO detail(Long approvalId) {
        return null;
    }
    @Override
    public HumanApprovalService.ApprovalResult approve(Long approvalId, String approver, String note) {
        return new HumanApprovalService.ApprovalResult("FALLBACK", "DEGRADED",
                "审批服务熔断降级，操作未执行，请稍后重试",
                "FEIGN_DEGRADE", "agent unavailable", null, null, 0L, null);
    }
    @Override
    public HumanApprovalService.ApprovalResult reject(Long approvalId, String approver, String reason) {
        return new HumanApprovalService.ApprovalResult("FALLBACK", "DEGRADED",
                "审批服务熔断降级，操作未执行，请稍后重试",
                "FEIGN_DEGRADE", "agent unavailable", null, null, 0L, null);
    }
    @Override
    public ApprovalDetailDTO createApproval(String userId, String traceId,
                                            com.rag.common.dto.request.ApprovalCreateRequest req) {
        return null; // 熔断降级：不创建审批单，交给上层返回可重试提示
    }
    @Override
    public List<ApprovalDTO> listApprovals(String userId, String status) {
        return List.of(); // 熔断降级：列表返回空，不阻塞页面
    }
    @Override
    public ApprovalDetailDTO updateApproval(Long approvalId, String userId,
                                            com.rag.common.dto.request.ApprovalUpdateRequest req) {
        return null; // 熔断降级：不修改审批单
    }
    @Override
    public ApprovalDetailDTO cancelApproval(Long approvalId, String userId) {
        return null; // 熔断降级：不撤销审批单
    }
}
