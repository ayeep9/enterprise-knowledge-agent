package com.rag.agent.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.config.AgentProperties;
import com.rag.agent.service.llm.ModelGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 工具调用策略路由器 ToolRouter（function calling 双策略，可配置）
 * ----------------------------------------------------------------------------
 * 策略：
 *   - tools_first（默认）：原生 OpenAI tools 参数发给模型，finish_reason=tool_calls
 *     时执行工具；模型不发 tool_calls 即视为直接回答。
 *   - prompt_json （兜底）：不传 tools 参数，在最后一条 user 消息后追加指令，
 *     要求模型输出 {"tool":"name","args":{...}} 的 JSON，由本类解析合成工具调用。
 *
 * 演示代码（Demo）：prompt_json 兜底仅解析首个 JSON 对象；
 * 生产推荐写法（Prod）：tools_first 失败率超阈值自动降级 prompt_json，
 *   并记录两种策略的工具识别准确率。
 */
@Slf4j
@Component
public class ToolRouter {

    /** LLM 网关 */
    private final ModelGateway gateway;

    /** Agent 参数（策略配置） */
    private final AgentProperties props;

    /** JSON 解析 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param gateway LLM 网关
     * @param props   Agent 参数
     */
    public ToolRouter(ModelGateway gateway, AgentProperties props) {
        this.gateway = gateway;
        this.props = props;
    }

    /**
     * 发起一次「模型决策」请求。
     *
     * @param messages 富消息序列
     * @param tools    tools schema 数组
     * @return 模型决策结果（可能携带 tool_calls）
     */
    public ModelGateway.ToolChatResult route(List<ModelGateway.RichMessage> messages,
                                             List<Map<String, Object>> tools) {
        if ("prompt_json".equalsIgnoreCase(props.getToolStrategy())) {
            return routeByPromptJson(messages);
        }
        // 默认：原生 tools 参数
        return gateway.chatWithTools(messages, tools);
    }

    /**
     * Prompt-JSON 兜底策略：不传 tools，追加指令后解析 JSON 工具调用。
     *
     * @param messages 消息序列（就地追加指令到最后一条 user）
     * @return 决策结果（解析出工具调用则合成 ToolCall）
     */
    @SuppressWarnings("unchecked")
    private ModelGateway.ToolChatResult routeByPromptJson(List<ModelGateway.RichMessage> messages) {
        List<ModelGateway.RichMessage> decorated = new ArrayList<>(messages);
        // 在最后一条消息后追加工具选择指令
        int last = decorated.size() - 1;
        ModelGateway.RichMessage tail = decorated.get(last);
        decorated.set(last, ModelGateway.RichMessage.of(tail.role(), tail.content()
                + "\n\n[系统] 你可以选择工具：knowledge_retrieval / weather_forecast。"
                + "如需调用工具，只输出 JSON {\"tool\":\"工具名\",\"args\":{...}}；"
                + "无需工具则直接回答用户。"));

        // 传空 tools 列表 → 网关退化为纯文本请求
        ModelGateway.ToolChatResult plain = gateway.chatWithTools(decorated, List.of());
        String answer = plain.answer();
        String toolName = extractToolName(answer);
        if (toolName == null) {
            // 模型未请求工具 → 直接回答
            return plain;
        }
        Map<String, Object> args = extractArgs(answer);
        log.info("[ToolRouter] prompt_json 策略识别工具: {} args={}", toolName, args);
        return new ModelGateway.ToolChatResult("", "tool_calls",
                List.of(new ModelGateway.ToolCall("call_prompt_json", toolName, args)), plain.usage());
    }

    /**
     * 从模型输出提取工具名。
     *
     * @param raw 模型输出
     * @return 工具名（无工具请求为 null）
     */
    private String extractToolName(String raw) {
        JsonNode node = firstJsonObject(raw);
        if (node == null) {
            return null;
        }
        JsonNode t = node.get("tool");
        return t == null ? null : t.asText();
    }

    /**
     * 从模型输出提取参数对象。
     *
     * @param raw 模型输出
     * @return args Map（缺失为空 Map）
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> extractArgs(String raw) {
        JsonNode node = firstJsonObject(raw);
        if (node == null) {
            return Map.of();
        }
        try {
            JsonNode args = node.get("args");
            if (args == null) {
                return Map.of();
            }
            return mapper.convertValue(args, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * 提取输出中首个 JSON 对象（容忍包裹文本）。
     *
     * @param raw 模型输出
     * @return JsonNode（解析失败为 null）
     */
    private JsonNode firstJsonObject(String raw) {
        if (raw == null) {
            return null;
        }
        int s = raw.indexOf('{');
        int e = raw.lastIndexOf('}');
        if (s < 0 || e <= s) {
            return null;
        }
        try {
            return mapper.readTree(raw.substring(s, e + 1));
        } catch (Exception ex) {
            return null;
        }
    }
}
