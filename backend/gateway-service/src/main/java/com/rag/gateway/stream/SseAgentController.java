package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.SseAgentStreamAdapter;
import com.rag.bridge.langchain4j.stream.StreamProperties;
import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * ============================================================================
 * P15 标准 SSE 流式接口 SseAgentController
 * ----------------------------------------------------------------------------
 *   GET /internal/agent/stream/chat?sessionId=&query=  : 标准事件流（text/event-stream）
 *   GET /internal/agent/stream/status                  : 适配器/会话写入/审计运行态
 *
 * 事件协议：meta → chunk* → (tool_call/tool_result)* → completion | error。
 * 鉴权：InternalAuthFilter 校验 X-Internal-Token；用户身份取 UserContext。
 * 开关：ai.agent.stream.enabled=false 时本接口立即返回单条 error 事件（code 6501），旧 /api/chat/stream 不受影响。
 * ============================================================================
 */
@RestController
@RequestMapping("/internal/agent/stream")
public class SseAgentController {

    private final ObjectProvider<SseAgentStreamAdapter> adapters;

    private final AgentStreamService service;

    private final StreamProperties streamProperties;

    /**
     * 构造控制器。
     *
     * @param adapters         流式适配器（可空）
     * @param service          编排服务
     * @param streamProperties 流式配置（请求时读取，支持 Nacos 热刷新关闭开关）
     */
    public SseAgentController(ObjectProvider<SseAgentStreamAdapter> adapters, AgentStreamService service,
            StreamProperties streamProperties) {
        this.adapters = adapters;
        this.service = service;
        this.streamProperties = streamProperties;
    }

    /**
     * 标准 SSE 流式问答。
     *
     * @param sessionId 会话 ID
     * @param query     用户问题
     * @return SSE 连接
     */
    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> chat(@RequestParam Long sessionId, @RequestParam String query) {
        if (!streamProperties.isEnabled()) {
            // 总开关热关闭：仍返回 SSE 短连接（仅一个 error 事件），旧 /api/chat/stream 链路完全不受影响。
            return ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(service.reject("标准化 SSE 已关闭（ai.agent.stream.enabled=false），请回退旧流式接口 /api/chat/stream"));
        }
        if (adapters.getIfAvailable() == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(service.open(UserContext.currentUserId(), sessionId, query));
    }

    /**
     * 流式运行态。
     *
     * @return 状态
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(service.status());
    }
}
