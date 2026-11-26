package com.rag.kb.repository;

import com.rag.kb.entity.ReindexTaskEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 重索引任务仓库（P29）。
 */
public interface ReindexTaskRepository extends JpaRepository<ReindexTaskEntity, Long> {

    /** 按任务 ID 查。 */
    Optional<ReindexTaskEntity> findByTaskId(Long taskId);

    /** 单空间任务列表（倒序）。 */
    List<ReindexTaskEntity> findByKbIdOrderByTaskIdDesc(String kbId);

    /** 单空间最近一次任务（冷却判定）。 */
    Optional<ReindexTaskEntity> findTopByKbIdOrderByTaskIdDesc(String kbId);

    /**
     * 幂等键是否被进行中的任务占用。
     * 只有 PENDING/RUNNING 才算占用：SUCCESS/FAILED 由冷却期防重（冷却到期后允许重试），
     * CANCELLED 允许人工立即重新触发。
     */
    @Query("select count(t) from ReindexTaskEntity t where t.kbId = :kbId "
            + "and t.windowFingerprint = :fp and t.status in ('PENDING','RUNNING')")
    long countActiveByFingerprint(@Param("kbId") String kbId, @Param("fp") String fp);

    /** 待执行任务。 */
    List<ReindexTaskEntity> findByStatusOrderByTaskIdAsc(String status);

    /** CAS 置 RUNNING（避免重复消费）。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update ReindexTaskEntity t set t.status = 'RUNNING', t.updateTime = :now "
            + "where t.taskId = :taskId and t.status = 'PENDING'")
    int markRunning(@Param("taskId") Long taskId, @Param("now") LocalDateTime now);

    /** 进度更新（仅 RUNNING 生效）。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update ReindexTaskEntity t set t.docTotal = :total, t.docDone = :done, t.updateTime = :now "
            + "where t.taskId = :taskId and t.status = 'RUNNING'")
    int updateProgress(@Param("taskId") Long taskId, @Param("total") int total,
                       @Param("done") int done, @Param("now") LocalDateTime now);

    /** 撤销（PENDING/RUNNING）。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update ReindexTaskEntity t set t.status = 'CANCELLED', t.detail = :detail, "
            + "t.cooldownUntil = :cooldownUntil, t.updateTime = :now "
            + "where t.taskId = :taskId and t.status in ('PENDING','RUNNING')")
    int cancel(@Param("taskId") Long taskId, @Param("detail") String detail,
               @Param("cooldownUntil") LocalDateTime cooldownUntil, @Param("now") LocalDateTime now);

    /** 条件收尾（仅 RUNNING，防止撤销后被覆盖）。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update ReindexTaskEntity t set t.status = :status, t.detail = :detail, t.docDone = :done, "
            + "t.cooldownUntil = :cooldownUntil, t.updateTime = :now "
            + "where t.taskId = :taskId and t.status = 'RUNNING'")
    int finish(@Param("taskId") Long taskId, @Param("status") String status, @Param("detail") String detail,
               @Param("done") int done, @Param("cooldownUntil") LocalDateTime cooldownUntil,
               @Param("now") LocalDateTime now);

    /** 批量查询（报表）。 */
    List<ReindexTaskEntity> findByTaskIdIn(Collection<Long> ids);
}