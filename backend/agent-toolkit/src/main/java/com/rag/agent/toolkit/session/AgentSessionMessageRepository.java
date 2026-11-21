package com.rag.agent.toolkit.session;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * 会话消息 Repository（P13）。
 *
 * 接口名带 Agent 前缀，避免与存量仓库的默认 Bean 名冲突（同 SessionRepository 说明）。
 */
public interface AgentSessionMessageRepository extends JpaRepository<SessionMessageEntity, Long> {

    /**
     * 全量按序加载（压缩逻辑用）。
     *
     * @param sessionId 会话 ID
     * @return 升序消息
     */
    List<SessionMessageEntity> findBySessionIdOrderBySeqAsc(Long sessionId);

    /**
     * 有效消息（未压缩）按序加载。
     *
     * @param sessionId 会话 ID
     * @return 升序消息
     */
    List<SessionMessageEntity> findBySessionIdAndCompressedFalseOrderBySeqAsc(Long sessionId);

    /**
     * 分页加载（历史回溯）。
     *
     * @param sessionId 会话 ID
     * @param pageable  分页
     * @return 分页
     */
    Page<SessionMessageEntity> findBySessionIdOrderBySeqAsc(Long sessionId, Pageable pageable);

    /**
     * 最后一条消息（seq 分配用）。
     *
     * @param sessionId 会话 ID
     * @return 消息
     */
    Optional<SessionMessageEntity> findTopBySessionIdOrderBySeqDesc(Long sessionId);

    /**
     * 会话消息计数。
     *
     * @param sessionId 会话 ID
     * @return 数量
     */
    long countBySessionId(Long sessionId);

    /**
     * 已压缩计数。
     *
     * @param sessionId 会话 ID
     * @return 数量
     */
    long countBySessionIdAndCompressedTrue(Long sessionId);

    /**
     * 批量标记折叠（JPQL 批量更新，避免逐行 flush）。
     *
     * @param sessionId 会话 ID
     * @param maxSeq    折叠范围上界（含）
     * @return 更新行数
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update SessionMessageEntity m set m.compressed = true "
            + "where m.sessionId = :sessionId and m.seq <= :maxSeq and m.compressed = false")
    int markCompressed(@Param("sessionId") Long sessionId, @Param("maxSeq") int maxSeq);

    /**
     * 物理清空会话消息（clear 接口）。
     *
     * @param sessionId 会话 ID
     * @return 删除行数
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("delete from SessionMessageEntity m where m.sessionId = :sessionId")
    int deleteBySessionId(@Param("sessionId") Long sessionId);
}