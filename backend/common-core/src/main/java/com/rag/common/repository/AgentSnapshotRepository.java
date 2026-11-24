package com.rag.common.repository;

import com.rag.common.entity.AgentSnapshotEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 会话快照 Repository（P26：rag_agent_snapshot 表）。
 */
public interface AgentSnapshotRepository extends JpaRepository<AgentSnapshotEntity, Long> {

    /** 按 Agent 任务 ID 查询快照（task_id 唯一）。 */
    Optional<AgentSnapshotEntity> findByTaskId(String taskId);

    /** 按审批单 ID 查询快照（审批回调恢复时使用）。 */
    Optional<AgentSnapshotEntity> findByApprovalId(Long approvalId);

    /** 原子更新快照状态与最终回答（避免并发重复恢复）。 */
    @Modifying
    @Transactional
    @Query("UPDATE AgentSnapshotEntity s SET s.status = :status, s.finalAnswer = :finalAnswer, "
            + "s.updateTime = :now, s.resumeCount = s.resumeCount + 1 "
            + "WHERE s.taskId = :taskId AND s.status = 'PENDING_APPROVAL'")
    int casResume(@Param("taskId") String taskId,
                  @Param("status") String status,
                  @Param("finalAnswer") String finalAnswer,
                  @Param("now") LocalDateTime now);

    /** 审批拒绝时终止快照（不续跑）。 */
    @Modifying
    @Transactional
    @Query("UPDATE AgentSnapshotEntity s SET s.status = 'REJECTED', s.updateTime = :now "
            + "WHERE s.taskId = :taskId AND s.status = 'PENDING_APPROVAL'")
    int markRejected(@Param("taskId") String taskId, @Param("now") LocalDateTime now);
}
