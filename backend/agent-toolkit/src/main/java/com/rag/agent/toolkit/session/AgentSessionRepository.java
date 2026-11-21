package com.rag.agent.toolkit.session;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 会话 Repository（P13）：JPA + Specification 动态查询，不写拼接 SQL。
 *
 * 接口名带 Agent 前缀：common-core 已有 com.rag.common.repository.SessionRepository
 * （/api/sessions 聊天会话），同名会让 Spring Data 的默认 Bean 名 sessionRepository
 * 相互覆盖，最终注入类型不匹配（P13 实测踩到）。
 */
public interface AgentSessionRepository extends JpaRepository<SessionEntity, Long>,
        JpaSpecificationExecutor<SessionEntity> {

    /**
     * 按 ID + 归属用户查询（普通用户越权防护的第一道过滤）。
     *
     * @param id     会话 ID
     * @param userId 用户
     * @return 会话
     */
    Optional<SessionEntity> findByIdAndUserId(Long id, String userId);

    /**
     * 用户会话列表（最近活跃优先）。
     *
     * @param userId 用户
     * @param pageable 分页
     * @return 分页
     */
    Page<SessionEntity> findByUserIdAndDeletedFalseOrderByUpdatedAtDesc(String userId, Pageable pageable);

    /**
     * 指定用户 + 状态计数。
     *
     * @param userId 用户
     * @param status 状态
     * @return 数量
     */
    long countByUserIdAndStatusAndDeletedFalse(String userId, SessionStatus status);

    /**
     * 到期且仍活跃的会话（TTL 淘汰任务用，按过期时间升序）。
     *
     * @param now      当前时间
     * @param pageable 批量大小
     * @return 会话列表
     */
    @Query("select s from AgentSessionEntity s where s.status = com.rag.agent.toolkit.session.SessionStatus.ACTIVE "
            + "and s.deleted = false and s.expireAt is not null and s.expireAt <= :now order by s.expireAt asc")
    List<SessionEntity> findExpired(@Param("now") LocalDateTime now, Pageable pageable);

    /**
     * 全量会话计数。
     *
     * @return 数量
     */
    long countByDeletedFalse();

    /**
     * 按状态计数。
     *
     * @param status 状态
     * @return 数量
     */
    long countByStatusAndDeletedFalse(SessionStatus status);
}