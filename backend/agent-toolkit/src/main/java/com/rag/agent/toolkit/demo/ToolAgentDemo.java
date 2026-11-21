package com.rag.agent.toolkit.demo;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.invoke.ToolInvocationAspect;
import com.rag.agent.toolkit.obs.ToolCallRecorder;
import com.rag.agent.toolkit.registry.ToolRegistry;
import com.rag.agent.toolkit.session.SessionChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 工具调用示例 ToolAgentDemo（P11）
 * ----------------------------------------------------------------------------
 * 用 P10 桥接模型 + 注册中心工具表构建 LangChain4j Agent：
 *   - 总开关关闭 / 无可见工具 / 无模型 → 直接走 {@code ChatModel.chat()}，不生成 function call
 *     （纯文本问答降级，门禁②）；
 *   - 正常 → AiServices 注入 tools(map)，由框架完成 function call 解析与多轮工具调用；
 *   - 每次调用写 MDC sessionId，供切面留痕关联 tool_records.session_id。
 * ============================================================================
 */
public class ToolAgentDemo {

    private static final Logger log = LoggerFactory.getLogger(ToolAgentDemo.class);

    private final ToolRegistry registry;

    private final ToolProperties properties;

    private final ObjectProvider<ChatModel> chatModelProvider;

    private final ToolCallRecorder recorder;

    private final ObjectProvider<SessionChatMemoryProvider> sessionMemoryProvider;

    /**
     * P11 兼容构造器（无持久化记忆）。
     *
     * @param registry          注册中心
     * @param properties        配置
     * @param chatModelProvider P10 桥接模型（可空）
     * @param recorder          埋点收集器
     */
    public ToolAgentDemo(ToolRegistry registry, ToolProperties properties,
                         ObjectProvider<ChatModel> chatModelProvider, ToolCallRecorder recorder) {
        this(registry, properties, chatModelProvider, recorder, null);
    }

    /**
     * 构造 Demo（P13 注入持久化会话记忆）。
     *
     * @param registry               注册中心
     * @param properties             配置
     * @param chatModelProvider      P10 桥接模型（可空）
     * @param recorder               埋点收集器
     * @param sessionMemoryProvider  P13 会话记忆提供者（可空 → 内存窗口）
     */
    public ToolAgentDemo(ToolRegistry registry, ToolProperties properties,
                         ObjectProvider<ChatModel> chatModelProvider, ToolCallRecorder recorder,
                         ObjectProvider<SessionChatMemoryProvider> sessionMemoryProvider) {
        this.registry = registry;
        this.properties = properties;
        this.chatModelProvider = chatModelProvider;
        this.recorder = recorder;
        this.sessionMemoryProvider = sessionMemoryProvider;
    }

    /**
     * 执行一轮问答。
     *
     * @param sessionId 会话 ID（空则 default）
     * @param message   用户消息
     * @return mode/answer/sessionId/visibleTools/toolCalls 等
     */
    public Map<String, Object> chat(String sessionId, String message) {
        String sid = sessionId == null || sessionId.isBlank() ? "default" : sessionId.trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", sid);
        out.put("toolkitEnabled", properties.isEnabled());
        int visible = registry.visibleTools().size();
        out.put("visibleTools", visible);

        ChatModel model = chatModelProvider == null ? null : chatModelProvider.getIfAvailable();
        if (model == null) {
            out.put("mode", "no-model");
            out.put("answer", "模型未就绪：当前无可用 ChatModel（Ollama 保持停止，门禁以 Mock 模型验证）。");
            out.put("toolCalls", recorder == null ? 0 : recorder.recent(20).size());
            return out;
        }
        if (!properties.isEnabled() || visible == 0) {
            out.put("mode", "plain");
            out.put("degraded", true);
            out.put("answer", model.chat(message));
            out.put("toolCalls", 0);
            log.info("[ToolAgent] 降级纯文本问答 toolkitEnabled={} visibleTools={}", properties.isEnabled(), visible);
            return out;
        }
        MDC.put(ToolInvocationAspect.MDC_SESSION, sid);
        try {
            SessionChatMemoryProvider persistent =
                    sessionMemoryProvider == null ? null : sessionMemoryProvider.getIfAvailable();
            ToolAgent agent = AiServices.builder(ToolAgent.class)
                    .chatModel(model)
                    .chatMemoryProvider(persistent != null ? persistent
                            : id -> MessageWindowChatMemory.withMaxMessages(
                                    properties.getDemo().getMaxMemoryMessages()))
                    .maxSequentialToolsInvocations(properties.getDemo().getMaxToolInvocations())
                    .tools(registry.toolMap())
                    .build();
            String answer = agent.chat(sid, message);
            out.put("mode", "tool-agent");
            out.put("answer", answer);
            out.put("toolCalls", recorder == null ? 0 : recorder.recent(20).size());
            return out;
        } finally {
            MDC.remove(ToolInvocationAspect.MDC_SESSION);
        }
    }

    /** 模型是否可用（状态接口展示）。 */
    public boolean modelAvailable() {
        return chatModelProvider != null && chatModelProvider.getIfAvailable() != null;
    }
}
