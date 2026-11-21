package com.rag.bridge.langchain4j.web;

import com.rag.bridge.langchain4j.bridge.BridgeCircuitBreaker;
import com.rag.bridge.langchain4j.config.BridgeProperties;
import com.rag.bridge.langchain4j.demo.BridgeAgentDemo;
import com.rag.bridge.langchain4j.health.BridgeModelHealthProbe;
import com.rag.bridge.langchain4j.health.ModelProbeResult;
import com.rag.bridge.langchain4j.springai.OpenAiCompatibleUrlResolver;
import com.rag.common.error.AiErrorCodeEnum;
import com.rag.common.error.AiErrorCodeMapper;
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
import org.springframework.web.bind.annotation.RequestParam;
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
    private final ObjectProvider<BridgeModelHealthProbe> probeProvider;

    /** P14：URL 归一组件（status 展示最终请求地址，门禁①取证）。 */
    private final OpenAiCompatibleUrlResolver urlResolver = new OpenAiCompatibleUrlResolver();

    public BridgeController(BridgeProperties properties,
                            ObjectProvider<ChatModel> chatModelProvider,
                            ObjectProvider<StreamingChatModel> streamingChatModelProvider,
                            ObjectProvider<BridgeCircuitBreaker> breakerProvider,
                            ObjectProvider<BridgeAgentDemo> demoProvider,
                            ObjectProvider<BridgeModelHealthProbe> probeProvider) {
        this.properties = properties;
        this.chatModelProvider = chatModelProvider;
        this.streamingChatModelProvider = streamingChatModelProvider;
        this.breakerProvider = breakerProvider;
        this.demoProvider = demoProvider;
        this.probeProvider = probeProvider;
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

        // P14：URL 归一结果（门禁①：一眼看出是否重复 /v1）
        Map<String, Object> urlView = new LinkedHashMap<>();
        urlView.put("urlCompatEnabled", properties.getUrlCompat().isEnabled());
        try {
            OpenAiCompatibleUrlResolver.ResolvedUrl resolved = urlResolver.resolve(
                    model.getBaseUrl(), properties.getUrlCompat().isEnabled());
            urlView.put("originalBaseUrl", resolved.originalBaseUrl());
            urlView.put("resolvedBaseUrl", resolved.baseUrl());
            urlView.put("completionsPath", resolved.completionsPath());
            urlView.put("embeddingsPath", resolved.embeddingsPath());
            urlView.put("finalUrl", resolved.completionsUrl());
            urlView.put("v1Stripped", resolved.v1Stripped());
            urlView.put("note", resolved.note());
        } catch (RuntimeException error) {
            urlView.put("error", error.getMessage());
        }
        body.put("url", urlView);

        Map<String, Object> probeView = new LinkedHashMap<>();
        probeView.put("enabled", properties.getProbe().isEnabled());
        probeView.put("timeoutMs", properties.getProbe().getTimeoutMs());
        probeView.put("endpoint", "/internal/bridge/health/model");
        body.put("probe", probeView);

        body.put("errorCodeCatalogSize", AiErrorCodeEnum.values().length);
        body.put("description", properties.describe());
        return body;
    }

    /**
     * P14 门禁②：模型健康探针（独立于业务链路）。
     * <p>HTTP 语义：up→200；down→503（便于容器就绪探针/监控直接判活）；disabled→200（非故障）。</p>
     *
     * @param timeoutMs 可选覆盖超时（毫秒，clamp 100–60000）
     * @return 探测结果（含统一 code/type/category）
     */
    @GetMapping("/health/model")
    public ResponseEntity<Map<String, Object>> modelHealth(
            @RequestParam(name = "timeoutMs", required = false) Long timeoutMs) {
        BridgeModelHealthProbe probe = probeProvider.getIfAvailable();
        if (probe == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("code", AiErrorCodeEnum.MODEL_UNAVAILABLE.getCode(),
                            "type", AiErrorCodeEnum.MODEL_UNAVAILABLE.getType(),
                            "message", "探针 Bean 未装配"));
        }
        ModelProbeResult result = timeoutMs == null ? probe.probe() : probe.probe(timeoutMs);
        if (!result.enabled()) {
            return ResponseEntity.ok(result.toView());
        }
        return result.up()
                ? ResponseEntity.ok(result.toView())
                : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(result.toView());
    }

    /**
     * P14 门禁③：统一异常码表（全量 + 按既有 error_type 反查）。
     * <p>P12 审计表 error_type 里的 INVALID_ARGUMENT / FORBIDDEN / RATE_LIMITED / TOOL_DISABLED /
     * BUSINESS_ERROR / DOWNSTREAM_TIMEOUT 可直接映射到 63xx，无 Schema 变更。</p>
     *
     * @param type 可选：既有 error_type 字符串（如 FORBIDDEN）
     * @return 码表与映射结果
     */
    @GetMapping("/error-codes")
    public Map<String, Object> errorCodes(@RequestParam(name = "type", required = false) String type) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", AiErrorCodeEnum.values().length);
        body.put("catalog", AiErrorCodeEnum.catalog());
        if (type != null && !type.isBlank()) {
            AiErrorCodeEnum mapped = AiErrorCodeMapper.fromLegacyType(type);
            body.put("queryType", type);
            body.put("mapped", mapped == null ? null : mapped.toView());
        }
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
