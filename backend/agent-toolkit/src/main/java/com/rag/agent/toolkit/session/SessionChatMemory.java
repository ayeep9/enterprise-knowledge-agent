package com.rag.agent.toolkit.session;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * ============================================================================
 * LangChain4j ChatMemory 持久化适配 SessionChatMemory（P13 交付物 7）
 * ----------------------------------------------------------------------------
 * 行为：
 *   1. id() 返回会话 ID 字符串，AiServices 用它做记忆隔离；
 *   2. messages() 首次调用从数据库懒加载完整历史（含摘要行），之后用内存窗口
 *      保持同一轮内的即时一致性（避免异步落库导致的「刚写入读不到」）；
 *   3. add() 先写内存窗口（供本轮 prompt 立即可见），再异步落库；
 *   4. clear() 清空内存窗口并删除库中消息（保留会话行）；
 *   5. persistent=false（开关关闭/会话 ID 非法）时退化为纯内存 MessageWindowChatMemory。
 *
 * 存量链路无改动：本类只实现 LangChain4j 原生接口，不触碰 RAG 检索/工具/审计。
 * ============================================================================
 */
public class SessionChatMemory implements ChatMemory {

    private static final Logger log = LoggerFactory.getLogger(SessionChatMemory.class);

    private final SessionManager manager;

    private final Long sessionId;

    private final String userId;

    private final MessageWindowChatMemory window;

    private final boolean persistent;

    private volatile boolean loaded;

    /**
     * 构造持久化记忆。
     *
     * @param manager     会话管理器
     * @param sessionId   会话 ID
     * @param userId      归属用户
     * @param maxMessages 内存窗口上限
     * @param persistent  是否持久化（false=纯内存）
     */
    public SessionChatMemory(SessionManager manager, Long sessionId, String userId, int maxMessages,
                             boolean persistent) {
        this.manager = manager;
        this.sessionId = sessionId;
        this.userId = userId;
        this.persistent = persistent && sessionId != null && manager != null && manager.isEnabled();
        this.window = MessageWindowChatMemory.builder()
                .id(sessionId == null ? "memory" : String.valueOf(sessionId))
                .maxMessages(Math.max(2, maxMessages))
                .build();
    }

    @Override
    public Object id() {
        return sessionId == null ? "memory" : String.valueOf(sessionId);
    }

    @Override
    public void add(ChatMessage message) {
        if (message == null) {
            return;
        }
        ensureLoaded();
        window.add(message);
        if (!persistent) {
            return;
        }
        try {
            manager.appendAsync(sessionId, userId, message);
        } catch (RuntimeException ex) {
            log.warn("[Session] ChatMemory 落库失败（不阻断对话） sessionId={} err={}", sessionId,
                    ex.getMessage());
        }
    }

    @Override
    public List<ChatMessage> messages() {
        ensureLoaded();
        return window.messages();
    }

    @Override
    public void clear() {
        window.clear();
        if (!persistent) {
            return;
        }
        try {
            manager.clearMessages(sessionId, userId, false);
        } catch (RuntimeException ex) {
            log.warn("[Session] ChatMemory 清空失败 sessionId={} err={}", sessionId, ex.getMessage());
        }
        loaded = true;
    }

    /**
     * 是否持久化模式（单测断言用）。
     *
     * @return true=持久化
     */
    public boolean persistent() {
        return persistent;
    }

    /**
     * 从数据库懒加载一次历史。
     */
    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (this) {
            if (loaded) {
                return;
            }
            loaded = true;
            if (!persistent) {
                return;
            }
            try {
                List<ChatMessage> history = manager.loadChatMessages(sessionId, userId, false);
                if (!history.isEmpty()) {
                    window.add(history);
                    log.info("[Session] ChatMemory 加载历史 sessionId={} 消息={}条", sessionId, history.size());
                }
            } catch (RuntimeException ex) {
                log.warn("[Session] ChatMemory 历史加载失败，退化为空上下文 sessionId={} err={}", sessionId,
                        ex.getMessage());
            }
        }
    }
}
