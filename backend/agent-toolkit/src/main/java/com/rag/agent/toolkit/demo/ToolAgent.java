package com.rag.agent.toolkit.demo;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * ============================================================================
 * 示例 Agent 接口 ToolAgent（P11）
 * ----------------------------------------------------------------------------
 * 由 LangChain4j {@code AiServices} 动态实现：工具列表来自 ToolRegistry，
 * 底层模型为 P10 桥接后的 {@code dev.langchain4j.model.chat.ChatModel}（SpringAI 提供），
 * 因此工具调用（function call）解析、多轮记忆、工具轮次上限全部复用框架原生能力。
 * ============================================================================
 */
public interface ToolAgent {

    /**
     * 单轮问答（工具按需自动调用）。
     *
     * @param sessionId 会话 ID（记忆隔离键）
     * @param message   用户消息
     * @return 模型最终回复
     */
    @SystemMessage({
            "你是企业私有知识库的智能助手。",
            "当用户问题涉及文档元信息或日期计算时，优先调用已注册的工具获取事实，不要凭记忆编造。",
            "工具返回 JSON 错误时，按 error.type 决策：INVALID_ARGUMENT 修正参数后重试一次；",
            "FORBIDDEN/RATE_LIMITED/TOOL_DISABLED 不要重试，直接向用户说明原因。",
            "回答使用简体中文，简洁准确。"
    })
    String chat(@MemoryId String sessionId, @UserMessage String message);
}
