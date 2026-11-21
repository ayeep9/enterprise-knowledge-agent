package com.rag.agent.toolkit.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.demo.ToolAgentDemo;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import com.rag.agent.toolkit.obs.ToolCallRecorder;
import com.rag.agent.toolkit.registry.RegistryToolExecutor;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import com.rag.agent.toolkit.registry.ToolRegistry;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.springframework.beans.factory.ObjectProvider;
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
 * 工具中心运维/演示接口 ToolAgentController（P11）
 * ----------------------------------------------------------------------------
 *   GET  /internal/tool-agent/status  : 注册中心快照 + 模型可用性 + 最近调用（排障）
 *   POST /internal/tool-agent/demo    : {sessionId?, message} → Agent 问答（工具自动调用）
 *   POST /internal/tool-agent/invoke  : {tool, args, sessionId?} → 直接调用单个工具（门禁取证）
 *
 * 需网关内部鉴权头 X-Internal-Token；用户身份沿用 X-Auth-Token（UserContextFilter）。
 * ============================================================================
 */
@RestController
@RequestMapping("/internal/tool-agent")
public class ToolAgentController {

    private final ToolRegistry registry;

    private final ToolProperties properties;

    private final ToolAgentDemo demo;

    private final ToolCallRecorder recorder;

    private final ObjectMapper objectMapper;

    /**
     * 构造控制器。
     *
     * @param registry     注册中心
     * @param properties   配置
     * @param demo         示例 Agent（可空：demo.enabled=false 时无此 Bean）
     * @param recorder     埋点收集器
     * @param objectMapper JSON 序列化
     */
    public ToolAgentController(ToolRegistry registry, ToolProperties properties,
                               ObjectProvider<ToolAgentDemo> demo, ToolCallRecorder recorder,
                               ObjectMapper objectMapper) {
        this.registry = registry;
        this.properties = properties;
        this.demo = demo.getIfAvailable();
        this.recorder = recorder;
        this.objectMapper = objectMapper;
    }

    /**
     * 状态快照。
     *
     * @return 注册中心/模型/最近调用
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("toolkit", registry.snapshot());
        Map<String, Object> demoState = new LinkedHashMap<>();
        demoState.put("available", demo != null);
        demoState.put("enabled", properties.getDemo().isEnabled());
        demoState.put("maxToolInvocations", properties.getDemo().getMaxToolInvocations());
        demoState.put("modelAvailable", demo != null && demo.modelAvailable());
        out.put("demo", demoState);
        out.put("rateLimit", Map.of(
                "defaultPerMinute", properties.getRateLimit().getDefaultPerMinute(),
                "perUser", properties.getRateLimit().isPerUser()));
        out.put("recentCalls", recorder.snapshot(20));
        return out;
    }

    /**
     * Agent 问答（工具自动调用）。
     *
     * @param body {sessionId?, message}
     * @return 问答结果；demo 关闭返回 503
     */
    @PostMapping("/demo")
    public ResponseEntity<Map<String, Object>> demoChat(@RequestBody(required = false) Map<String, Object> body) {
        if (demo == null || !properties.getDemo().isEnabled()) {
            return ResponseEntity.status(503).body(Map.of("ok", false,
                    "error", "tool demo disabled (ai.agent.toolkit.demo.enabled=false)"));
        }
        Object message = body == null ? null : body.get("message");
        if (message == null || String.valueOf(message).isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "message 不能为空"));
        }
        Object sid = body.get("sessionId");
        Map<String, Object> result = demo.chat(sid == null ? null : String.valueOf(sid), String.valueOf(message));
        result.put("ok", true);
        return ResponseEntity.ok(result);
    }

    /**
     * 直接调用单个工具（绕过模型，用于门禁①②③④取证）。
     *
     * @param body {tool, args?, sessionId?}
     * @return 工具原始返回或错误 JSON
     */
    @PostMapping("/invoke")
    public ResponseEntity<Map<String, Object>> invoke(@RequestBody Map<String, Object> body) throws Exception {
        Object toolName = body.get("tool");
        if (toolName == null || String.valueOf(toolName).isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "tool 不能为空"));
        }
        ToolDescriptor descriptor = registry.find(String.valueOf(toolName)).orElse(null);
        if (descriptor == null) {
            return ResponseEntity.status(404).body(Map.of("ok", false, "error",
                    "工具未注册：" + toolName));
        }
        Object rawArgs = body.get("args");
        String argsJson = rawArgs == null ? "{}" : objectMapper.writeValueAsString(rawArgs);
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name(descriptor.name())
                .arguments(argsJson)
                .build();
        String result = new RegistryToolExecutor(descriptor).execute(request, body.get("sessionId"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", descriptor.name());
        out.put("result", result);
        out.put("ok", lastCallSucceeded(descriptor.name()));
        return ResponseEntity.ok(out);
    }

    /**
     * 判定本次调用是否成功：LangChain4j 的 DefaultToolExecutor 会把工具抛出的异常
     * 转成「异常消息字符串」作为工具返回值（不会再抛给调用方），因此这里以埋点记录
     * 的最后一条调用结果为准，避免把失败误报为 ok=true。
     *
     * @param tool 工具名
     * @return true = 成功
     */
    private boolean lastCallSucceeded(String tool) {
        List<ToolCallRecord> recent = recorder.recent(1);
        if (recent.isEmpty()) {
            return true;
        }
        ToolCallRecord last = recent.get(0);
        return !tool.equals(last.tool()) || last.ok();
    }
}
