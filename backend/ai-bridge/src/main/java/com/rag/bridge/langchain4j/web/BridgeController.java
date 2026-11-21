package com.rag.bridge.langchain4j.web;

import com.rag.bridge.langchain4j.bridge.BridgeCircuitBreaker;
import com.rag.bridge.langchain4j.config.BridgeProperties;
import com.rag.bridge.langchain4j.demo.BridgeAgentDemo;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P10 桥接层运维/自检入口（/internal/bridge/**，走网关内部鉴权 X-Internal-Token）
 * ----------------------------------------------------------------------------
 * GET  /internal/bridge/status —— 生效参数、Bean 装配状态、熔断计数（门禁①②取证）
 * POST /internal/bridge/demo   —— 用桥接模型 + 检索片段跑一次 LangChain4j 示例链（门禁③）
 *
 * 开关关闭时仍可访问 status（用于确认“Bean 不加载”），demo 返回 503。
 * ============================================================================
 */
@RestController
@RequestMapping("/internal/bridge")
public class BridgeController {

    private static final Logger log = LoggerFactory.getLogger(BridgeController.class);

    private final BridgeProperties properties;
    private final ObjectProvider<ChatModel> chatModelProvider;
    private final ObjectProvider<StreamingChatModel> streamingChatModelProvider;
    private final ObjectProvider<BridgeCircuitBreaker> breakerProvider;
    private final ObjectProvider<BridgeAgentDemo> demoProvider;

    public BridgeController(BridgeProperties properties,
                            ObjectProvider<ChatModel> chatModelProvider,
                            ObjectProvider<StreamingChatModel> streamingChatModelProvider,
                            ObjectProvider<BridgeCircuitBreaker> breakerProvider,
                            ObjectProvider<BridgeAgentDemo> demoProvider) {
        this.properties = properties;
        this.chatModelProvider = chatModelProvider;
        this.streamingChatModelProvider = streamingChatModelProvider;
        this.breakerProvider = breakerProvider;
        this.demoProvider = demoProvider;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        BridgeProperties.Model model = properties.getModel();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", properties.isEnabled());

        Map<String, Object> modelView = new LinkedHashMap<>();
        modelView.put("name", model.getName());
        modelView.put("baseUrl", model.getBaseUrl());
        modelView.put("temperature", model.getTemperature());
        modelView.put("topP", model.getTopP());
        modelView.put("maxTokens", model.getMaxTokens());
        modelView.put("contextWindow", model.getContextWindow());
        body.put("model", modelView);

        Map<String, Object> fallbackView = new LinkedHashMap<>();
        fallbackView.put("enabled", properties.getFallback().isEnabled());
        fallbackView.put("failureThreshold", properties.getFallback().getFailureThreshold());
        fallbackView.put("cooldownSeconds", properties.getFallback().getCooldownSeconds());
        body.put("fallback", fallbackView);

        Map<String, Object> runtime = new LinkedHashMap<>();
        runtime.put("chatModelBean", chatModelProvider.getIfAvailable() != null);
        runtime.put("streamingChatModelBean", streamingChatModelProvider.getIfAvailable() != null);
        BridgeCircuitBreaker breaker = breakerProvider.getIfAvailable();
        runtime.put("circuitBreakerBean", breaker != null);
        runtime.put("circuitOpen", breaker != null && breaker.isOpenRaw());
        runtime.put("consecutiveFailures", breaker == null ? -1 : breaker.consecutiveFailures());
        BridgeAgentDemo demo = demoProvider.getIfAvailable();
        runtime.put("demoBean", demo != null);
        runtime.put("demoSessions", demo == null ? 0 : demo.sessionCount());
        body.put("runtime", runtime);

        body.put("exceptionPassthrough", properties.getException().isPassthrough());
        body.put("description", properties.describe());
        return body;
    }

    @PostMapping("/demo")
    public ResponseEntity<Map<String, Object>> demo(@RequestBody(required = false) DemoRequest request) {
        BridgeAgentDemo demo = demoProvider.getIfAvailable();
        if (demo == null) {
            log.warn("[BridgeController] demo 请求被拒：桥接或示例链未启用（ai.bridge.enabled={}, ai.bridge.demo.enabled={}）",
                    properties.isEnabled(), properties.getDemo().isEnabled());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("code", 503, "message", "桥接或示例链未启用（检查 ai.bridge.enabled / ai.bridge.demo.enabled）"));
        }
        DemoRequest payload = request == null ? new DemoRequest(null, "", null) : request;
        BridgeAgentDemo.DemoAnswer answer = demo.answer(
                payload.sessionId(), payload.question(), payload.chunks());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", answer.sessionId());
        body.put("question", answer.question());
        body.put("chunkCount", answer.chunkCount());
        body.put("contextChars", answer.contextChars());
        body.put("answer", answer.answer());
        body.put("costMs", answer.costMs());
        body.put("tokenUsage", answer.tokenUsage() == null ? null : Map.of(
                "input", answer.tokenUsage().inputTokenCount() == null ? 0 : answer.tokenUsage().inputTokenCount(),
                "output", answer.tokenUsage().outputTokenCount() == null ? 0 : answer.tokenUsage().outputTokenCount()));
        return ResponseEntity.ok(body);
    }

    /** 示例链请求体。 */
    public record DemoRequest(String sessionId, String question, List<String> chunks) {
    }
}
