package com.rag.common.repository;

import com.rag.common.entity.ChatMessageEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 聊天消息 Repository。
 */
public interface ChatMessageRepository extends JpaRepository<ChatMessageEntity, Long> {

    /**
     * 查询某会话消息（按时间正序，Pageable 限制条数取最近 N 条再反转）。
     *
     * @param sessionId 会话 ID
     * @param pageable  分页（取最近 N 条）
     * @return 消息列表
     */
    List<ChatMessageEntity> findBySessionIdOrderByCreatedAtDesc(Long sessionId, Pageable pageable);

    /**
     * 查询某会话全部消息（正序）。
     *
     * @param sessionId 会话 ID
     * @return 消息列表
     */
    List<ChatMessageEntity> findBySessionIdOrderByCreatedAtAsc(Long sessionId);
}
