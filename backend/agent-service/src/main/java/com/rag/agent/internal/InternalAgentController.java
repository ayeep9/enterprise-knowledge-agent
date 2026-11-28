package com.rag.agent.internal;

import com.rag.agent.engine.AgentFacade;
import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.SeataDemoService;
import com.rag.common.config.LlmProperties;
import com.rag.common.dto.response.ApprovalDTO;
import com.rag.common.dto.response.ApprovalDetailDTO;
import com.rag.common.sse.StreamEventType;
import com.rag.common.sse.ToolDetailFrames;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    /** P26：统一门面（按 Nacos 配置路由 SpringAI 主线 / 自研状态机） */
    private final AgentFacade agentFacade;
    private final HumanApprovalService approvalService;
    /** P4-2：Seata 演示服务（rag.seata.enabled=true 才装配，否则为空） */
    private final ObjectProvider<SeataDemoService> seataDemo;

    /** P30：工具明细帧开关（默认关，与 gateway 同键，Nacos 热刷新）。 */
    @Value("${ai.agent.stream.tool-detail-enabled:false}")
    private boolean toolDetailEnabled;
    /** P5-C：LLM 配置（llm.stream.enabled 开关） */
    private final LlmProperties llmProps;
    /** P5-A：内部流式产出线程池（agent 跑 MainAgent 后按事件推给 gateway，不阻塞请求线程） */
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool();

    public InternalAgentController(AgentFacade agentFacade, HumanApprovalService approvalService,
                                   ObjectProvider<SeataDemoService> seataDemo,
                                   LlmProperties llmProps) {
        this.agentFacade = agentFacade;
        this.approvalService = approvalService;
        this.seataDemo = seataDemo;
        this.llmProps = llmProps;
    }

    /**
     * P5-A 内部流式事件产出：跑与 /internal/agent/chat 完全相同的 MainAgent 编排（业务零变更），
     * 但把结果拆成 step、delta、done 事件以 text/event-stream 推给 gateway（gateway 再透传给前端）。
     * ----------------------------------------------------------------------------
     * 不对外开 SSE：仅 /internal/**，由 InternalAuthFilter 校验 X-Internal-Token。
     * 业务零变更：仍是 mainAgent.run(...)，只是把同步返回改成事件序列（与单体本地 SSE 同构）。
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody Map<String, Object> body) {
        String traceId = String.valueOf(body.getOrDefault("traceId", ""));
        Long sessionId = ((Number) body.get("sessionId")).longValue();
        String userId = String.valueOf(body.get("userId"));
        String message = String.valueOf(body.get("message"));
        @SuppressWarnings("unchecked")
        Set<Long> visible = new HashSet<>(((List<Number>) body.getOrDefault("visibleDocIds", List.of()))
                .stream().map(Number::longValue).toList());
        // P31：空间由网关透传（X-Kb-Id），在流式线程内写入 MDC，供工具指标解析
        String kbId = body.get("kbId") == null ? null : String.valueOf(body.get("kbId"));

        SseEmitter emitter = new SseEmitter(120_000L);
        // 客户端断开（gateway 取消）时记录，便于资源回收观测
        emitter.onCompletion(() -> log.info("[InternalAgent] /internal/chat/stream 完成 traceId={}", traceId));
        emitter.onTimeout(() -> log.warn("[InternalAgent] /internal/chat/stream 超时 traceId={}", traceId));
        streamExecutor.submit(() -> {
            if (kbId != null && !kbId.isBlank()) {
                MDC.put("kbId", kbId.trim());
            }
            try {
                log.info("[InternalAgent] /internal/chat/stream traceId={} sessionId={} user={} stream={}",
                        traceId, sessionId, userId, llmProps.isStreamEnabled());
                // P5-C：llm.stream.enabled=true → LLM stream=true 逐 token 实时产出 delta；
                // false → P5-A 同步跑完后按 20 字分段回放（兜底，行为不变）。
                final MainAgent.MainAgentResult[] holder = new MainAgent.MainAgentResult[1];
                if (llmProps.isStreamEnabled()) {
                    holder[0] = agentFacade.run(traceId, sessionId, userId, message, visible,
                            token -> {
                                try {
                                    emitter.send(SseEmitter.event().name(StreamEventType.DELTA.eventName())
                                            .data(Map.of("text", token)));
                                } catch (Exception ex) {
                                    // 前端断开：停止后续推送
                                    log.info("[InternalAgent] delta 推送中断 traceId={}", traceId);
                                    throw new RuntimeException("client-disconnect", ex);
                                }
                            });
                } else {
                    holder[0] = agentFacade.run(traceId, sessionId, userId, message, visible);
                }
                MainAgent.MainAgentResult result = holder[0];
                // 1) step 轨迹
                if (result.steps() != null) {
                    Map<String, Map<String, Object>> pending = new LinkedHashMap<>();
                    for (var s : result.steps()) {
                        Map<String, Object> ev = new LinkedHashMap<>();
                        ev.put("type", s.type());
                        ev.put("detail", s.detail());
                        emitter.send(SseEmitter.event().name(StreamEventType.STEP.eventName()).data(ev));
                        // P30：开关开启时补发工具明细帧（关闭时协议与旧版一致）
                        emitToolDetail(emitter, s.type(), s.detail(), pending);
                    }
                }
                // 2) delta 增量
                String reply = result.reply() == null ? "" : result.reply();
                if (!llmProps.isStreamEnabled()) {
                    // P5-A 兜底：同步结果按 20 字一块回放
                    int chunk = 20;
                    for (int i = 0; i < reply.length(); i += chunk) {
                        String piece = reply.substring(i, Math.min(i + chunk, reply.length()));
                        emitter.send(SseEmitter.event().name(StreamEventType.DELTA.eventName())
                                .data(Map.of("text", piece)));
                    }
                }
                // 3) done
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("reply", reply);
                done.put("approvalId", result.approvalId());
                emitter.send(SseEmitter.event().name(StreamEventType.DONE.eventName()).data(done));
                emitter.send(StreamEventType.DONE_MARKER.eventName());
                emitter.complete();
            } catch (Exception e) {
                log.error("[InternalAgent] /internal/chat/stream 失败 traceId={}", traceId, e);
                try {
                    emitter.send(SseEmitter.event().name(StreamEventType.DONE.eventName())
                            .data(Map.of("error", e.getMessage())));
                } catch (Exception ignored) {
                    // 连接已断
                }
                emitter.completeWithError(e);
            } finally {
                // 线程池复用，必须清掉本次请求的空间标签
                MDC.remove("kbId");
            }
        });
        return emitter;
    }

    /** P30：按开关补发 tool_detail；非工具 step 或配对缺失时静默跳过。 */
    private void emitToolDetail(SseEmitter emitter, String type, Map<String, Object> detail,
                                Map<String, Map<String, Object>> pending) {
        if (!toolDetailEnabled || detail == null) {
            return;
        }
        Map<String, Object> frame = ToolDetailFrames.frame(type, detail, pending);
        if (frame == null) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(ToolDetailFrames.EVENT_NAME).data(frame));
        } catch (Exception ex) {
            log.debug("[InternalAgent] tool_detail 发送失败（连接可能已断开）: {}", ex.getMessage());
        }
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
        return agentFacade.run(traceId, sessionId, userId, message, visible);
    }

    /**
     * P26：引擎路由状态（门禁②/⑦ 观测用）。
     * mode=当前配置模式，activeEngine=实际生效引擎，springAiAvailable=主线依赖是否就绪。
     */
    @GetMapping("/agent/engine")
    public Map<String, Object> engineStatus() {
        return agentFacade.status();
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

    /** P30：远程创建审批单（工具调用审批/人工复核）。 */
    @PostMapping("/approval")
    public ApprovalDetailDTO create(@RequestParam("userId") String userId,
                                    @RequestParam(value = "traceId", required = false) String traceId,
                                    @RequestBody com.rag.common.dto.request.ApprovalCreateRequest req) {
        com.rag.common.entity.ApprovalEntity e = approvalService.createRequest(
                traceId == null || traceId.isBlank() ? "manual-" + System.nanoTime() : traceId,
                req.getSessionId(), userId, req.getAction(), req.getParams(), req.getTarget(), req.getReason());
        log.info("[InternalAgent] /internal/approval 创建 id={} by={}", e.getApprovalId(), userId);
        return ApprovalDetailDTO.from(e);
    }

    /** P30：远程列表（按申请人 + 状态）。 */
    @GetMapping("/approval/list")
    public List<ApprovalDTO> list(@RequestParam("userId") String userId,
                                  @RequestParam(value = "status", required = false) String status) {
        return approvalService.list(userId, status).stream().map(ApprovalDTO::from).toList();
    }

    /** P30：远程修改 PENDING 审批单。 */
    @PutMapping("/approval/{id}")
    public ApprovalDetailDTO update(@PathVariable("id") Long approvalId,
                                    @RequestParam("userId") String userId,
                                    @RequestBody com.rag.common.dto.request.ApprovalUpdateRequest req) {
        return ApprovalDetailDTO.from(
                approvalService.updatePending(approvalId, userId, req.getReason(), req.getParams()));
    }

    /** P30：远程撤销 PENDING 审批单。 */
    @DeleteMapping("/approval/{id}")
    public ApprovalDetailDTO cancel(@PathVariable("id") Long approvalId,
                                    @RequestParam("userId") String userId) {
        return ApprovalDetailDTO.from(approvalService.cancel(approvalId, userId));
    }

    /**
     * P4-2 Seata 全局事务演示：审批态(agent RM1) + 文档软删(rag RM2) 跨服务强一致。
     * failAfter=true 用于实测全局回滚（rag 软删后抛错，两端撤销）。
     */
    @PostMapping("/seata/global-soft-delete")
    public Map<String, Object> seataGlobalSoftDelete(@RequestParam("approvalId") Long approvalId,
                                                     @RequestParam("docId") Long docId,
                                                     @RequestParam("userId") String userId,
                                                     @RequestParam(value = "failAfter", defaultValue = "false") boolean failAfter) {
        SeataDemoService svc = seataDemo.getIfAvailable();
        if (svc == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("globalStatus", "SEATA_DISABLED");
            r.put("message", "rag.seata.enabled!=true，Seata 未启用（降级路径）");
            return r;
        }
        log.info("[InternalAgent] /internal/seata/global-soft-delete approvalId={} docId={} failAfter={}", approvalId, docId, failAfter);
        return svc.globalSoftDelete(approvalId, docId, userId, failAfter);
    }
}
