package com.rag.agent.toolkit.session;

import com.rag.common.context.UserContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ============================================================================
 * ChatMemoryProvider 适配 SessionChatMemoryProvider（P13 交付物 7）
 * ----------------------------------------------------------------------------
 * AiServices 以 memoryId（会话 ID）请求记忆：
 *   - 开关开启且持久化可用 → SessionChatMemory（DB + 内存窗口）；
 *   - 开关关闭 / memoryId 非数字 / 任意异常 → MessageWindowChatMemory（内存临时会话，
 *     门禁④降级路径，对话不中断）。
 * ============================================================================
 */
public class SessionChatMemoryProvider implements ChatMemoryProvider {

    private static final Logger log = LoggerFactory.getLogger(SessionChatMemoryProvider.class);

    private final SessionManager manager;

    /**
     * 构造。
     *
     * @param manager 会话管理器
     */
    public SessionChatMemoryProvider(SessionManager manager) {
        this.manager = manager;
    }

    @Override
    public ChatMemory get(Object memoryId) {
        int maxMessages = manager == null ? 20 : manager.properties().clampedMaxMessages();
        Long sessionId = parse(memoryId);
        if (manager == null || !manager.isEnabled() || sessionId == null) {
            log.debug("[Session] ChatMemory 退化为内存临时会话 memoryId={}", memoryId);
            return MessageWindowChatMemory.builder()
                    .id(memoryId == null ? "memory" : String.valueOf(memoryId))
                    .maxMessages(Math.max(2, maxMessages))
                    .build();
        }
        return new SessionChatMemory(manager, sessionId, UserContext.currentUserId(), maxMessages, true);
    }

    /**
     * memoryId → 会话 ID（必须是数字，与 agent_session.id 对齐）。
     *
     * @param memoryId 记忆 ID
     * @return 会话 ID，非数字返回 null
     */
    static Long parse(Object memoryId) {
        if (memoryId == null) {
            return null;
        }
        if (memoryId instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(memoryId).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
