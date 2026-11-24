package com.rag.agent.engine;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.config.AgentProperties;
import com.rag.rag.tool.Tool;
import com.rag.rag.tool.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 工具双向适配器 ToolAdapter（P26 门禁③：一套工具定义，两套引擎通用）
 * ----------------------------------------------------------------------------
 * 方向 A（自研 Tool → SpringAI ToolCallback）：
 *   把 rag-service 的 {@link Tool}（name/description/parameters/execute）包装成
 *   Spring AI 的 ToolCallback，供 ReactAgent 原生 function calling 调用；
 *   调用时把鉴权上下文（__userId / __visibleDocIds）注入参数，权限判定仍由
 *   DeleteDocTool / KnowledgeBaseTool 内部复用存量逻辑完成。
 *
 * 方向 B（SpringAI ToolCallback → 自研 Tool）：
 *   把外部 ToolCallback 包成 rag Tool，可注册进存量 ToolRegistry 复用
 *   审批执行链路（ApprovalExecutionService）与工具审计。
 *
 * 高危工具（isHighRisk=true）默认不暴露给模型：delete_doc 仅经审批链路执行，
 * 避免模型绕过 HITL 直接调用。
 */
@Slf4j
@Component
public class ToolAdapter {

    private final ToolRegistry toolRegistry;
    private final AgentProperties agentProperties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ToolAdapter(ToolRegistry toolRegistry, AgentProperties agentProperties) {
        this.toolRegistry = toolRegistry;
        this.agentProperties = agentProperties;
    }

    /**
     * 方向 A：把可见的非高危工具转成 SpringAI ToolCallback 列表。
     *
     * @param userId        用户 ID（注入 __userId）
     * @param visibleDocIds 可见文档（注入 __visibleDocIds）
     * @return ToolCallback 列表
     */
    public List<ToolCallback> toSpringAiCallbacks(String userId, Set<Long> visibleDocIds) {
        List<ToolCallback> callbacks = new ArrayList<>();
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("__userId", userId);
        context.put("__visibleDocIds", visibleDocIds == null ? List.of() : new ArrayList<>(visibleDocIds));
        for (Tool tool : toolRegistry.all()) {
            if (tool.isHighRisk()) {
                continue;
            }
            callbacks.add(toSpringAiCallback(tool, context));
        }
        return callbacks;
    }

    /**
     * 方向 A（单个）：自研 Tool → SpringAI ToolCallback。
     *
     * @param tool    自研工具
     * @param context 每次调用注入的上下文参数（用户/可见文档）
     * @return ToolCallback
     */
    public ToolCallback toSpringAiCallback(Tool tool, Map<String, Object> context) {
        Map<String, Object> baseArgs = context == null ? Map.of() : new LinkedHashMap<>(context);
        ToolDefinition definition = DefaultToolDefinition.builder()
                .name(tool.name())
                .description(tool.description() == null ? tool.name() : tool.description())
                .inputSchema(inputSchema(tool))
                .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                Map<String, Object> args = new LinkedHashMap<>();
                if (toolInput != null && !toolInput.isBlank()) {
                    try {
                        args.putAll(objectMapper.readValue(toolInput,
                                new TypeReference<Map<String, Object>>() { }));
                    } catch (Exception e) {
                        throw new IllegalArgumentException(
                                "工具参数不是合法 JSON 对象[" + tool.name() + "]: " + e.getMessage(), e);
                    }
                }
                args.putAll(baseArgs);
                try {
                    String output = tool.execute(args);
                    return truncate(output);
                } catch (Exception e) {
                    throw new IllegalStateException(
                            "工具执行失败[" + tool.name() + "]: " + e.getMessage(), e);
                }
            }
        };
    }

    /**
     * 方向 B：SpringAI ToolCallback → 自研 Tool（可注册进 ToolRegistry 复用审批/审计）。
     *
     * @param callback SpringAI 工具回调
     * @return 自研 Tool
     */
    public Tool toRagTool(ToolCallback callback) {
        ToolDefinition def = callback.getToolDefinition();
        return new Tool() {
            @Override
            public String name() {
                return def.name();
            }

            @Override
            public String description() {
                return def.description();
            }

            @Override
            public Map<String, Object> parameters() {
                return parseSchema(def.inputSchema());
            }

            @Override
            public String execute(Map<String, Object> args) throws Exception {
                String json = objectMapper.writeValueAsString(args == null ? Map.of() : args);
                return callback.call(json);
            }
        };
    }

    /**
     * 由自研工具的 parameters() 片段生成完整 JSON Schema。
     */
    private String inputSchema(Tool tool) {
        Map<String, Object> properties = tool.parameters() == null ? Map.of() : tool.parameters();
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        List<String> required = new ArrayList<>();
        properties.forEach((k, v) -> {
            if (v instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("required"))) {
                required.add(k);
            }
        });
        schema.put("required", required);
        try {
            return objectMapper.writeValueAsString(schema);
        } catch (Exception e) {
            log.warn("[ToolAdapter] inputSchema 生成失败 tool={}: {}", tool.name(), e.getMessage());
            return "{\"type\":\"object\",\"properties\":{}}";
        }
    }

    /**
     * 解析 ToolCallback 的 inputSchema 为 properties 片段（方向 B 用）。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseSchema(String inputSchema) {
        if (inputSchema == null || inputSchema.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> schema = objectMapper.readValue(inputSchema,
                    new TypeReference<Map<String, Object>>() { });
            Object props = schema.get("properties");
            return props instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        } catch (Exception e) {
            log.warn("[ToolAdapter] inputSchema 解析失败: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * 工具输出截断（复用 rag.agent.tool-output-max-chars，防打爆上下文）。
     */
    private String truncate(String output) {
        if (output == null) {
            return "";
        }
        int max = agentProperties.getToolOutputMaxChars();
        if (max > 0 && output.length() > max) {
            return output.substring(0, max) + "…(truncated)";
        }
        return output;
    }
}
