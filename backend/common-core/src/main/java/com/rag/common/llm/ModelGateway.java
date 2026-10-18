package com.rag.common.llm;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * ============================================================================
 * 大模型网关接口 ModelGateway（契约 §4：多模型扩展点）
 * ----------------------------------------------------------------------------
 * P1：chat() 纯文本补全（OpenAiCompatModelGateway 实现）。
 * P2：新增 chatWithTools() function calling 能力（原生 tools 参数），
 *     默认实现降级为纯文本 chat()，未实现 tools 的模型（如纯文本远端）仍可工作。
 * 对接 DeepSeek / Gemini 时新增实现类 + 配置切换，ChatService/ReActLoop 不感知。
 */
public interface ModelGateway {

    /**
     * 单条消息（OpenAI messages 协议条目）。
     *
     * @param role    system/user/assistant
     * @param content 文本内容
     */
    record ChatMessage(String role, String content) {
    }

    /**
     * 一次补全结果。
     *
     * @param answer 模型输出正文
     * @param usage  token 用量
     */
    record ChatResult(String answer, Usage usage) {
    }

    /**
     * 工具调用条目（finish_reason=tool_calls 时产出）。
     *
     * @param id      OpenAI tool_call id
     * @param name    工具名
     * @param args    工具参数（模型输出的 JSON 已解析为 Map）
     */
    record ToolCall(String id, String name, Map<String, Object> args) {
    }

    /**
     * 富消息（function calling 场景：assistant 携带 tool_calls、tool 角色携带 tool_call_id）。
     * P1 的 {@link ChatMessage} 保持不变（纯文本链路不破坏）；
     * ReAct 循环内部统一使用本类型。
     *
     * @param role        system/user/assistant/tool
     * @param content     文本内容（tool 角色为工具返回值）
     * @param toolCallId  tool 角色回灌时关联的 call id（可空）
     * @param toolName    tool 角色对应的工具名（可空）
     * @param toolCalls   assistant 发起的工具调用列表（可空）
     */
    record RichMessage(String role, String content, String toolCallId,
                       String toolName, List<ToolCall> toolCalls) {

        /**
         * 快速构造纯文本消息。
         *
         * @param role    角色
         * @param content 文本
         * @return RichMessage
         */
        public static RichMessage of(String role, String content) {
            return new RichMessage(role, content, null, null, null);
        }
    }

    /**
     * function calling 一次补全结果。
     *
     * @param answer      模型正文（无工具调用时即最终答案）
     * @param finishReason stop / tool_calls / length 等
     * @param toolCalls   模型决定调用的工具（为空表示模型选择直接回答）
     * @param usage       token 用量
     */
    record ToolChatResult(String answer, String finishReason, List<ToolCall> toolCalls, Usage usage) {
    }

    /**
     * 同步对话补全（非流式，纯文本）。
     *
     * @param messages 上下文消息列表（system + 历史 + 当前问题）
     * @return 补全结果（含 usage）
     */
    ChatResult chat(List<ChatMessage> messages);

    /**
     * 带工具的对话补全（function calling）。
     * 默认实现：降级为纯文本 chat()，不识别 tool_calls（无 tools 能力的模型扩展点）。
     *
     * @param messages 富消息列表（可含 assistant.tool_calls / tool 回灌）
     * @param tools    OpenAI tools schema 数组（为空表示不启用原生 function calling）
     * @return 补全结果（含工具调用决策）
     */
    default ToolChatResult chatWithTools(List<RichMessage> messages, List<Map<String, Object>> tools) {
        // 默认降级：只把最后一条 user/system 文本喂给纯文本接口
        StringBuilder sb = new StringBuilder();
        for (RichMessage m : messages) {
            if ("user".equals(m.role()) || "system".equals(m.role())) {
                sb.append(m.content()).append('\n');
            }
        }
        ChatResult r = chat(List.of(new ChatMessage("user", sb.toString())));
        return new ToolChatResult(r.answer(), "stop", List.of(), r.usage());
    }

    /**
     * 当前网关使用的模型名（日志/展示用）。
     *
     * @return 模型名
     */
    String modelName();

    /**
     * P5-C：流式对话补全（stream=true，逐 token 推送）。
     * 默认实现：未实现流式的网关退化为同步 chat()，把整段答案作为一个 token 推给 onToken，
     * 保证老实现类零破坏；OpenAiCompatModelGateway 覆盖为真实 SSE 逐 token。
     *
     * @param messages  上下文消息列表
     * @param onToken   每收到一个增量文本就回调（逐 token；可被 agent/gateway 直接转 SSE delta）
     * @return 完整答案（同 chat() 的 answer）+ usage
     */
    default ChatResult streamChat(List<ChatMessage> messages, Consumer<String> onToken) {
        ChatResult r = chat(messages);
        if (onToken != null && r.answer() != null && !r.answer().isEmpty()) {
            onToken.accept(r.answer());
        }
        return r;
    }
}
