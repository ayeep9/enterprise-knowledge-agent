package com.rag.gateway.feign;

import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.agent.service.agent.MainAgent;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P4-1 gateway→agent 远程客户端（服务名 rag-agent，经 Nacos 发现，端口 18081）
 * ----------------------------------------------------------------------------
 * 覆盖：主代理编排（chat）+ 人工审批（pending/detail/approve/reject）。
 * 高危写（approve/reject）Feign 重试保持默认关闭（NEVER_RETRY），防副作用重复。
 * 内部鉴权：GatewayFeignConfig 统一注入 X-Internal-Token。
 */
@FeignClient(name = "rag-agent", path = "/internal", fallback = AgentFeignFallback.class)
public interface AgentFeignClient {

    /** 远程主代理编排。 */
    @PostMapping("/agent/chat")
    MainAgent.MainAgentResult chat(@RequestBody Map<String, Object> body);

    /** 远程待审批列表。 */
    @GetMapping("/approval/pending")
    List<ApprovalDTO> pending(@RequestParam("userId") String userId);

    /** 远程审批详情。 */
    @GetMapping("/approval/{id}")
    ApprovalDetailDTO detail(@PathVariable("id") Long approvalId);

    /** 远程批准。 */
    @PostMapping("/approval/{id}/approve")
    HumanApprovalService.ApprovalResult approve(@PathVariable("id") Long approvalId,
                                                 @RequestParam("approver") String approver,
                                                 @RequestParam(value = "note", required = false) String note);

    /** 远程拒绝。 */
    @PostMapping("/approval/{id}/reject")
    HumanApprovalService.ApprovalResult reject(@PathVariable("id") Long approvalId,
                                                @RequestParam("approver") String approver,
                                                @RequestParam("reason") String reason);

    /** P30：远程创建审批单。 */
    @PostMapping("/approval")
    ApprovalDetailDTO createApproval(@RequestParam("userId") String userId,
                                     @RequestParam(value = "traceId", required = false) String traceId,
                                     @RequestBody com.rag.common.dto.request.ApprovalCreateRequest req);

    /** P30：远程列表。 */
    @GetMapping("/approval/list")
    List<ApprovalDTO> listApprovals(@RequestParam("userId") String userId,
                                    @RequestParam(value = "status", required = false) String status);

    /** P30：远程修改 PENDING 审批单。 */
    @PutMapping("/approval/{id}")
    ApprovalDetailDTO updateApproval(@PathVariable("id") Long approvalId,
                                     @RequestParam("userId") String userId,
                                     @RequestBody com.rag.common.dto.request.ApprovalUpdateRequest req);

    /** P30：远程撤销 PENDING 审批单。 */
    @DeleteMapping("/approval/{id}")
    ApprovalDetailDTO cancelApproval(@PathVariable("id") Long approvalId,
                                     @RequestParam("userId") String userId);
}
