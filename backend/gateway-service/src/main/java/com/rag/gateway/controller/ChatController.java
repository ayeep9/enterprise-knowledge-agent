package com.rag.gateway.controller;

import com.rag.common.ApiResponse;
import com.rag.agent.service.agent.MainAgent;
import com.rag.common.config.LlmProperties;
import com.rag.common.context.UserContext;
import com.rag.common.llm.Usage;
import com.rag.common.sse.ToolDetailFrames;
import com.rag.common.dto.request.ChatRequest;
import com.rag.common.dto.response.ChatResponse;
import com.rag.gateway.chat.AgentChatPort;
import com.rag.gateway.chat.ChatService;
import com.rag.gateway.chat.RemoteChatStreamClient;
import com.rag.gateway.chat.SseProperties;
import com.rag.gateway.chat.SseSessionRegistry;
import com.rag.gateway.slo.SloExecutionService;
import com.rag.gateway.slo.SloRequestContext;
import com.rag.gateway.tenant.StreamingMaskSupport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 问答控制器（契约 §6：POST /api/chat、GET /api/chat/stream SSE）
 * ----------------------------------------------------------------------------
 * SSE 事件序列（P2）：
 *   step(QUERY_REWRITE/DECISION/TOOL_CALL/TOOL_RESULT)* → step(ANSWER)
 *   → delta* → done → [DONE]
 *
 * P5-A 双模式（sse.mode，默认 local）：
 *   local  ：gateway 单体跑原 SSE 逻辑（chatService.chat 后回放，与 P4 完全一致，不删除）。
 *   remote ：gateway 维持 SSE 长连接，经 WebClient 流式调 agent /internal/chat/stream，
 *            逐事件透传；agent 不对外开 SSE，内部接口带 X-Internal-Token。
 */
@Slf4j
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    /** 问答服务 */
    private final ChatService chatService;
    /** P5-A SSE 配置 */
    private final SseProperties sseProps;
    /** P5-A 长连接注册（断连/超时回收） */
    private final SseSessionRegistry registry;
    /** P5-A remote 模式 WebClient 流式转发客户端 */
    private final RemoteChatStreamClient remoteStream;
    /** P5-C：主代理调用端口（local 进程内直调，逐 token） */
    private final AgentChatPort agentChatPort;
    /** P5-C：LLM 流式开关 */
    private final LlmProperties llmProps;
    /** P31：SLO 管控执行器（开关关闭时内部直连 ChatService） */
    private final SloExecutionService sloExecutionService;

    /** P30：工具明细帧开关（默认关；Nacos 热刷新）。 */
    @Value("${ai.agent.stream.tool-detail-enabled:false}")
    private boolean toolDetailEnabled;

    /**
     * Spring 构造注入。
     */
    public ChatController(ChatService chatService, SseProperties sseProps,
                          SseSessionRegistry registry, RemoteChatStreamClient remoteStream,
                          AgentChatPort agentChatPort, LlmProperties llmProps,
                          SloExecutionService sloExecutionService) {
        this.chatService = chatService;
        this.sseProps = sseProps;
        this.registry = registry;
        this.remoteStream = remoteStream;
        this.agentChatPort = agentChatPort;
        this.llmProps = llmProps;
        this.sloExecutionService = sloExecutionService;
    }

    /**
     * 同步问答。
     *
     * @param req { sessionId, message }
     * @return ChatResponse
     */
    @PostMapping
    public ApiResponse<ChatResponse> chat(@RequestBody ChatRequest req, HttpServletRequest request,
                                          HttpServletResponse response) {
        // P31：SLO 网关层管控（优先级 / 快慢池隔离 / 热点旁路 / 慢采样），关闭时内部直连 ChatService
        Object attr = request.getAttribute(SloRequestContext.ATTR);
        SloRequestContext ctx = attr instanceof SloRequestContext c ? c : null;
        try {
            return ApiResponse.ok(sloExecutionService.chat(req, ctx));
        } finally {
            // 响应体由 Spring MVC 在过滤器返回前写出（已提交），取证头必须在此处落盘
            if (ctx != null) {
                writeSloHeaders(ctx, response);
            }
        }
    }

    /** 门禁②③④取证头：请求落在哪个池/线程、优先级、违规原因、引擎。 */
    private static void writeSloHeaders(SloRequestContext ctx, HttpServletResponse response) {
        if (ctx.getPool() != null) {
            response.setHeader("X-Slo-Pool", ctx.getPool());
        }
        response.setHeader("X-Slo-Priority", String.valueOf(ctx.getPriority()));
        if (ctx.getBreach() != null && !ctx.getBreach().isBlank()) {
            response.setHeader("X-Slo-Breach", ctx.getBreach());
        }
        if (ctx.getEngineMode() != null) {
            response.setHeader("X-Slo-Engine", ctx.getEngineMode());
        }
        if (ctx.getThreadName() != null) {
            response.setHeader("X-Slo-Thread", ctx.getThreadName());
        }
    }

    /** P30：按开关补发 tool_detail；非工具 step 或配对缺失时静默跳过。 */
    private void emitToolDetail(SseEmitter emitter, String type, Object detail,
                                Map<String, Map<String, Object>> pending) {
        if (!toolDetailEnabled || !(detail instanceof Map<?, ?> raw)) {
            return;
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        raw.forEach((k, v) -> normalized.put(String.valueOf(k), v));
        Map<String, Object> frame = ToolDetailFrames.frame(type, normalized, pending);
        if (frame == null) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(ToolDetailFrames.EVENT_NAME).data(frame));
        } catch (Exception ex) {
            log.debug("[ChatController] tool_detail 发送失败（连接可能已断开）: {}", ex.getMessage());
        }
    }

    /**
     * SSE 流式问答。
     * local  ：同步拿完整结果后回放（原实现，不删）。
     * remote ：WebClient 订阅 agent 内部流，逐事件透传。
     *
     * @param sessionId 会话 ID
     * @param message   问题
     * @return SseEmitter
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam("sessionId") Long sessionId,
                             @RequestParam("message") String message,
                             @RequestHeader(value = "X-Kb-Id", required = false) String kbId) {
        String userId = UserContext.currentUserId();
        if ("remote".equalsIgnoreCase(sseProps.getMode())) {
            return streamRemote(sessionId, message, userId, kbId);
        }
        return streamLocal(sessionId, message, userId);
    }

    /** local 模式：llm.stream.enabled=true 走进程内逐 token；否则原同步回放（P5A 兜底）。 */
    private SseEmitter streamLocal(Long sessionId, String message, String userId) {
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());
        registry.register(sessionId + "-" + userId, emitter);
        // P30：脱敏开关在请求线程固化——delta 回调可能跑在 Agent 线程池，ThreadLocal 会丢
        StreamingMaskSupport mask = new StreamingMaskSupport();
        try {
            String reply;
            Usage usage = Usage.EMPTY;
            long latencyMs = 0;
            String traceId = null;
            // P5-C：真流式——前置(begin) + 进程内 MainAgent.runStream(onDelta) + 收尾(finish)
            if (llmProps.isStreamEnabled()) {
                StringBuilder direct = new StringBuilder();
                ChatService.StreamCtx ctx = chatService.begin(sessionId, message, userId, direct);
                traceId = ctx.traceId();
                if (direct.length() > 0) {
                    reply = direct.toString();
                    emitter.send(SseEmitter.event().name("step").data(Map.of("type", "ANSWER", "detail", Map.of("mode", "direct"))));
                    // P30：直接回复同样脱敏（权限提示虽不含 PII，统一出口避免遗漏）
                    emitter.send(SseEmitter.event().name("delta")
                            .data(Map.of("text", mask.maskText(reply))));
                } else {
                    // P30：local 逐 token 路径绕过 AgentStreamService，这里单独做“边界安全”脱敏
                    MainAgent.MainAgentResult result =
                            agentChatPort.runStream(traceId, sessionId, userId, message, ctx.visibleDocIds(),
                                    token -> {
                                        try {
                                            String masked = mask.accept(token);
                                            if (!masked.isEmpty()) {
                                                emitter.send(SseEmitter.event().name("delta")
                                                        .data(Map.of("text", masked)));
                                            }
                                        } catch (Exception ex) {
                                            throw new RuntimeException("client-disconnect", ex);
                                        }
                                    });
                    // 扣留的尾巴（可能是不完整手机号）在流尾补发，避免丢字
                    String tail = mask.flush();
                    if (!tail.isEmpty()) {
                        emitter.send(SseEmitter.event().name("delta").data(Map.of("text", tail)));
                    }
                    // steps 在最终答案之后补发（与 remote agent 端一致）
                    if (result.steps() != null) {
                        Map<String, Map<String, Object>> pending = new LinkedHashMap<>();
                        for (var s : result.steps()) {
                            emitter.send(SseEmitter.event().name("step")
                                    .data(Map.of("type", s.type(), "detail", s.detail(), "ts", System.currentTimeMillis())));
                            // P30：开关开启时补发工具明细帧（默认关，协议不变）
                            emitToolDetail(emitter, s.type(), s.detail(), pending);
                        }
                    }
                    reply = result.reply();
                    usage = result.usage();
                    latencyMs = result.latencyMs();
                    chatService.finish(ctx, reply, usage,
                            result.steps().stream().map(s -> new ChatResponse.AgentStep(s.type(), s.detail())).toList(),
                            null);
                }
                if (direct.length() > 0) {
                    usage = Usage.EMPTY;
                    latencyMs = 0;
                }
            } else {
                // P5-A 兜底：同步跑完整答案后按 20 字回放
                ChatResponse resp = chatService.chat(sessionId, message, userId);
                Map<String, Map<String, Object>> pendingDetail = new LinkedHashMap<>();
                if (resp.getAgentSteps() != null) {
                    for (ChatResponse.AgentStep step : resp.getAgentSteps()) {
                        Map<String, Object> event = new LinkedHashMap<>();
                        event.put("type", step.type());
                        event.put("detail", step.detail());
                        event.put("ts", System.currentTimeMillis());
                        emitter.send(SseEmitter.event().name("step").data(event));
                        // P30：回放路径同样按开关补发工具明细帧
                        emitToolDetail(emitter, step.type(), step.detail(), pendingDetail);
                    }
                }
                reply = resp.getReply();
                usage = resp.getTokens() == null ? Usage.EMPTY :
                        new Usage(0, resp.getTokens().completion(), resp.getTokens().total());
                latencyMs = resp.getLatencyMs();
                traceId = resp.getTraceId();
                // P30：回放路径同样走边界安全脱敏（分片回放也可能切断敏感串）
                int chunkSize = 20;
                for (int i = 0; i < reply.length(); i += chunkSize) {
                    String piece = reply.substring(i, Math.min(i + chunkSize, reply.length()));
                    String masked = mask.accept(piece);
                    if (!masked.isEmpty()) {
                        emitter.send(SseEmitter.event().name("delta").data(Map.of("text", masked)));
                    }
                }
                String tail = mask.flush();
                if (!tail.isEmpty()) {
                    emitter.send(SseEmitter.event().name("delta").data(Map.of("text", tail)));
                }
            }
            reply = reply == null ? "" : reply;
            Map<String, Object> done = new LinkedHashMap<>();
            // P30：done.reply 是全文，整串掩码兜底（DB 落库仍为明文）
            done.put("reply", mask.maskText(reply));
            done.put("tokens", Map.of("prompt", usage.promptTokens(),
                    "completion", usage.completionTokens(),
                    "total", usage.totalTokens()));
            done.put("latencyMs", latencyMs);
            done.put("traceId", traceId);
            done.put("sessionId", sessionId);
            emitter.send(SseEmitter.event().name("done").data(done));
            emitter.send("[DONE]");
            emitter.complete();
        } catch (Exception e) {
            log.error("[ChatController] SSE 问答失败", e);
            try {
                emitter.send(SseEmitter.event().name("done")
                        .data(Map.of("error", e.getMessage())));
            } catch (Exception ignored) {
            }
            emitter.completeWithError(e);
        }
        return emitter;
    }

    /** remote 模式：gateway 做会话/落库/权限前置，WebClient 订阅 agent 流并透传。 */
    private SseEmitter streamRemote(Long sessionId, String message, String userId, String kbId) {
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());
        // 超过最大连接数直接拒绝，防资源耗尽
        if (registry.activeCount() >= sseProps.getMaxConnections()) {
            try {
                emitter.send(SseEmitter.event().name("done").data(Map.of("error", "SSE 连接数已达上限")));
            } catch (Exception ignored) {
            }
            emitter.complete();
            return emitter;
        }
        StringBuilder direct = new StringBuilder();
        ChatService.StreamCtx ctx;
        try {
            ctx = chatService.begin(sessionId, message, userId, direct);
        } catch (Exception e) {
            try {
                emitter.send(SseEmitter.event().name("done").data(Map.of("error", e.getMessage())));
            } catch (Exception ignored) {
            }
            emitter.completeWithError(e);
            return emitter;
        }
        registry.register(ctx.traceId(), emitter);

        // 无权限分支：本地直接回固定话术，不调 agent
        if (direct.length() > 0) {
            String reply = direct.toString();
            try {
                String masked = new StreamingMaskSupport().maskText(reply);
                emitter.send(SseEmitter.event().name("step").data(Map.of("type", "ANSWER", "detail", Map.of("mode", "direct"))));
                emitter.send(SseEmitter.event().name("delta").data(Map.of("text", masked)));
                emitter.send(SseEmitter.event().name("done").data(Map.of("reply", masked)));
                emitter.send("[DONE]");
            } catch (Exception ignored) {
            }
            emitter.complete();
            return emitter;
        }

        // 组 agent 请求体并发起流式转发
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", ctx.traceId());
        body.put("sessionId", sessionId);
        body.put("userId", userId);
        body.put("message", message);
        body.put("visibleDocIds", new ArrayList<>(ctx.visibleDocIds()));
        // P31：空间随请求体传给 agent，供工具指标 space 标签与工具空间解析使用
        if (kbId != null && !kbId.isBlank()) {
            body.put("kbId", kbId.trim());
        }

        remoteStream.forward(ctx, body, emitter, doneData -> {
            // gateway 收尾：落 assistant 消息 + 记指标（usage 用估算，不阻塞流）
            String reply = doneData.get("reply") == null ? "" : String.valueOf(doneData.get("reply"));
            List<ChatResponse.AgentStep> steps = List.of();
            chatService.finish(ctx, reply, Usage.EMPTY, steps, null);
        });
        return emitter;
    }
}
