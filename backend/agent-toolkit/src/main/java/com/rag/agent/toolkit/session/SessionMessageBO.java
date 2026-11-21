package com.rag.agent.toolkit.session;

import java.time.LocalDateTime;

/**
 * 会话消息业务对象 SessionMessageBO（P13）。
 *
 * @param id        主键
 * @param sessionId 会话 ID
 * @param seq       顺序号
 * @param role      消息类型
 * @param content   ChatMessage JSON
 * @param charCount 字符数
 * @param compressed 是否折叠
 * @param createdAt 写入时间
 */
public record SessionMessageBO(Long id, Long sessionId, int seq, String role, String content,
                               int charCount, boolean compressed, LocalDateTime createdAt) {

    /**
     * 实体 → BO。
     *
     * @param e 实体
     * @return BO
     */
    public static SessionMessageBO from(SessionMessageEntity e) {
        return new SessionMessageBO(e.getId(), e.getSessionId(), e.getSeq(), e.getRole(), e.getContent(),
                e.getCharCount(), e.isCompressed(), e.getCreatedAt());
    }
}
