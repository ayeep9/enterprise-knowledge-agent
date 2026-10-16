package com.rag.agent.controller;

import com.rag.agent.common.ApiResponse;
import com.rag.agent.context.UserContext;
import com.rag.agent.dto.request.ChatRequest;
import com.rag.agent.dto.response.ChatResponse;
import com.rag.agent.service.chat.ChatService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 问答控制器（契约 §6：POST /api/chat、GET /api/chat/stream SSE）
 * ----------------------------------------------------------------------------
 * SSE 事件序列（P2）：
 *   step(QUERY_REWRITE/DECISION/TOOL_CALL/TOOL_RESULT)* → step(ANSWER)
 *   → delta* → done → data:[DONE]
 */
@Slf4j
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    /** 问答服务 */
    private final ChatService chatService;

    /**
     * Spring 构造注入。
     *
     * @param chatService 问答服务
     */
    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * 同步问答。
     *
     * @param req { sessionId, message }
     * @return ChatResponse
     */
    @PostMapping
    public ApiResponse<ChatResponse> chat(@RequestBody ChatRequest req) {
        String userId = UserContext.currentUserId();
        return ApiResponse.ok(chatService.chat(req.getSessionId(), req.getMessage(), userId));
    }

    /**
     * SSE 流式问答（同步拿完整结果后回放：先逐条推 step 轨迹，再按字符块推 delta）。
     *
     * @param sessionId 会话 ID
     * @param message   问题
     * @return SseEmitter
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam("sessionId") Long sessionId,
                             @RequestParam("message") String message) {
        SseEmitter emitter = new SseEmitter(120_000L);
        String userId = UserContext.currentUserId();
        try {
            ChatResponse resp = chatService.chat(sessionId, message, userId);

            // 1) step 事件：逐条回放 Agent 轨迹（QUERY_REWRITE/DECISION/TOOL_CALL/TOOL_RESULT/ANSWER）
            if (resp.getAgentSteps() != null) {
                for (ChatResponse.AgentStep step : resp.getAgentSteps()) {
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("type", step.type());
                    event.put("detail", step.detail());
                    event.put("ts", System.currentTimeMillis());
                    emitter.send(SseEmitter.event().name("step").data(event));
                }
            }

            // 2) delta 事件：按 20 字一块回放（演示简化，生产应透传 LLM stream=true）
            String reply = resp.getReply() == null ? "" : resp.getReply();
            int chunkSize = 20;
            for (int i = 0; i < reply.length(); i += chunkSize) {
                String piece = reply.substring(i, Math.min(i + chunkSize, reply.length()));
                emitter.send(SseEmitter.event().name("delta").data(Map.of("text", piece)));
            }

            // 3) done 事件
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("reply", reply);
            done.put("tokens", Map.of("prompt", resp.getTokens().prompt(),
                    "completion", resp.getTokens().completion(),
                    "total", resp.getTokens().total()));
            done.put("latencyMs", resp.getLatencyMs());
            done.put("traceId", resp.getTraceId());
            done.put("sessionId", resp.getSessionId());
            emitter.send(SseEmitter.event().name("done").data(done));

            // 4) 结束标记（OpenAI SSE 约定）
            emitter.send("[DONE]");
            emitter.complete();
        } catch (Exception e) {
            log.error("[ChatController] SSE 问答失败", e);
            try {
                emitter.send(SseEmitter.event().name("done")
                        .data(Map.of("error", e.getMessage())));
            } catch (Exception ignored) {
                // 连接已断开
            }
            emitter.completeWithError(e);
        }
        return emitter;
    }
}
