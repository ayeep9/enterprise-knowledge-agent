package com.rag.common.repository;

import com.rag.common.entity.SessionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * 会话 Repository。
 */
public interface SessionRepository extends JpaRepository<SessionEntity, Long> {

    /**
     * 按用户列出会话（倒序）。
     *
     * @param userId 用户 ID
     * @return 会话列表
     */
    List<SessionEntity> findByUserIdOrderByCreatedAtDesc(String userId);

    /**
     * 查询会话并校验归属。
     *
     * @param sessionId 会话 ID
     * @param userId    用户 ID
     * @return 会话（可能为空）
     */
    Optional<SessionEntity> findBySessionIdAndUserId(Long sessionId, String userId);
}
