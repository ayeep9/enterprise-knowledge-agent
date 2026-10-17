package com.rag.agent.internal;

import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.agent.service.agent.MainAgent;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * P4-1 agent-service 内部 REST 契约（/internal 前缀，供 gateway 经 OpenFeign 调用）
 * ----------------------------------------------------------------------------
 * 把 MainAgent 编排 + 人工审批远程化，业务方法零变更——只是把进程内 Bean 调用换成 HTTP。
 * 内部鉴权：InternalAuthFilter 校验 X-Internal-Token（Demo 静态 token）。
 * 契约：
 *   POST /internal/agent/chat                 主代理编排（MainAgent.run）
 *   GET  /internal/approval/pending?userId=   待审批列表
 *   GET  /internal/approval/{id}             审批详情（轮询异步执行态）
 *   POST /internal/approval/{id}/approve      批准（?approver=&note=）
 *   POST /internal/approval/{id}/reject       拒绝（?approver=&reason=）
 */
@Slf4j
@RestController
@RequestMapping("/internal")
public class InternalAgentController {

    private final MainAgent mainAgent;
    private final HumanApprovalService approvalService;

    public InternalAgentController(MainAgent mainAgent, HumanApprovalService approvalService) {
        this.mainAgent = mainAgent;
        this.approvalService = approvalService;
    }

    /** 远程主代理编排：traceId/sessionId/userId/message/visibleDocIds → MainAgentResult。 */
    @PostMapping("/agent/chat")
    public MainAgent.MainAgentResult chat(@RequestBody Map<String, Object> body) {
        String traceId = String.valueOf(body.getOrDefault("traceId", ""));
        Long sessionId = ((Number) body.get("sessionId")).longValue();
        String userId = String.valueOf(body.get("userId"));
        String message = String.valueOf(body.get("message"));
        @SuppressWarnings("unchecked")
        Set<Long> visible = new HashSet<>(((List<Number>) body.getOrDefault("visibleDocIds", List.of()))
                .stream().map(Number::longValue).toList());
        log.info("[InternalAgent] /internal/agent/chat traceId={} sessionId={} user={}", traceId, sessionId, userId);
        return mainAgent.run(traceId, sessionId, userId, message, visible);
    }

    /** 远程待审批列表。 */
    @GetMapping("/approval/pending")
    public List<ApprovalDTO> pending(@RequestParam("userId") String userId) {
        List<ApprovalDTO> list = approvalService.listPending(userId).stream()
                .map(ApprovalDTO::from).toList();
        log.info("[InternalAgent] /internal/approval/pending user={} 共{}条", userId, list.size());
        return list;
    }

    /** 远程审批详情。 */
    @GetMapping("/approval/{id}")
    public ApprovalDetailDTO detail(@PathVariable("id") Long approvalId) {
        return ApprovalDetailDTO.from(approvalService.getDetail(approvalId));
    }

    /** 远程批准（异步受理，立即返回 QUEUED，前端轮询 detail）。 */
    @PostMapping("/approval/{id}/approve")
    public HumanApprovalService.ApprovalResult approve(@PathVariable("id") Long approvalId,
                                                       @RequestParam("approver") String approver,
                                                       @RequestParam(value = "note", required = false) String note) {
        log.info("[InternalAgent] /internal/approval/{}/approve by={}", approvalId, approver);
        return approvalService.approve(approvalId, approver, note);
    }

    /** 远程拒绝。 */
    @PostMapping("/approval/{id}/reject")
    public HumanApprovalService.ApprovalResult reject(@PathVariable("id") Long approvalId,
                                                      @RequestParam("approver") String approver,
                                                      @RequestParam("reason") String reason) {
        log.info("[InternalAgent] /internal/approval/{}/reject by={}", approvalId, approver);
        return approvalService.reject(approvalId, approver, reason);
    }
}
