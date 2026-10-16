package com.rag.common.repository;

import com.rag.common.entity.ApprovalEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 人工审批 Repository（契约 §6 approvals 表；P1 项3：状态 CAS）。
 */
public interface ApprovalRepository extends JpaRepository<ApprovalEntity, Long> {

    /**
     * 查询某用户发起的待审批单（GET /api/approvals/pending 数据源）。
     *
     * @param requesterId 申请人
     * @param status      审批状态（PENDING）
     * @return 审批单列表（按创建时间倒序）
     */
    List<ApprovalEntity> findByRequesterIdAndStatusOrderByCreatedAtDesc(String requesterId, String status);

    /**
     * P1 项3：原子状态 CAS —— 仅当当前状态为 PENDING 时才置为目标终态。
     * ------------------------------------------------------------------------
     * 演示代码（Demo）：
     *   UPDATE approvals SET status=:newStatus, approver_id=:approverId,
     *     resolved_at=:resolvedAt WHERE approval_id=:id AND status='PENDING';
     *   单条 UPDATE 在 MySQL InnoDB 行锁下是原子的：两个并发请求只有一个能拿到
     *   affectedRows=1，另一个拿到 0 → 业务码 APPROVAL_STATE_CHANGED，杜绝双通过。
     * 生产推荐写法（Prod）：配合 @Version 乐观锁 + 失败重试退避，审计字段单独写。
     *
     * @param id          审批单 ID
     * @param newStatus   目标终态（APPROVED / REJECTED）
     * @param approverId  审批人
     * @param resolvedAt  处理时间
     * @return 受影响行数（1=抢锁成功，0=已被别人处理）
     */
    @Modifying
    @Transactional
    @Query("UPDATE ApprovalEntity a SET a.status = :newStatus, a.approverId = :approverId, "
            + "a.resolvedAt = :resolvedAt WHERE a.approvalId = :id AND a.status = 'PENDING'")
    int casResolvePENDING(@Param("id") Long id,
                          @Param("newStatus") String newStatus,
                          @Param("approverId") String approverId,
                          @Param("resolvedAt") LocalDateTime resolvedAt);

    /**
     * P1 项3（配合）：审批通过但高危工具执行失败时，把失败原因追加到 reason 审计字段。
     * （仅在 CAS 抢锁成功后调用，不影响状态。）
     *
     * @param id     审批单 ID
     * @param reason 追加后的完整 reason
     * @return 受影响行数
     */
    @Modifying
    @Transactional
    @Query("UPDATE ApprovalEntity a SET a.reason = :reason WHERE a.approvalId = :id")
    int updateReason(@Param("id") Long id, @Param("reason") String reason);

    /**
     * P2 项4：原子更新异步执行状态（QUEUED/RUNNING/SUCCEEDED/FAILED）及结果信息。
     * ------------------------------------------------------------------------
     * 演示代码（Demo）：approve 同步执行，无此状态；
     * 生产推荐写法（Prod）：多实例时此状态应落库（而非内存），配合 MQ 消费幂等键
     *   （以 approval_id 为幂等键，重复投递只执行一次）。
     *
     * @param id           审批单 ID
     * @param state        执行状态：QUEUED/RUNNING/SUCCEEDED/FAILED
     * @param finalAnswer  成功时的最终答案（失败传 null）
     * @param errorMessage 失败原因（成功传 null）
     * @return 受影响行数
     */
    @Modifying
    @Transactional
    @Query("UPDATE ApprovalEntity a SET a.executionState = :state, "
            + "a.finalAnswer = :finalAnswer, a.errorMessage = :errorMessage, a.errorCode = :errorCode "
            + "WHERE a.approvalId = :id")
    int updateExecutionState(@Param("id") Long id,
                             @Param("state") String state,
                             @Param("finalAnswer") String finalAnswer,
                             @Param("errorMessage") String errorMessage,
                             @Param("errorCode") String errorCode);
}
