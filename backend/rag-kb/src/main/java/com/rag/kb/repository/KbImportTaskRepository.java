package com.rag.kb.repository;

import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.Collection;
import java.util.Optional;

/**
 * 导入任务仓库（P17，动态条件查询走 Specification）。
 */
public interface KbImportTaskRepository extends JpaRepository<KbImportTaskEntity, Long>,
        JpaSpecificationExecutor<KbImportTaskEntity> {

    /** 活跃任务数（并发阈值判定）。 */
    long countByStatusIn(Collection<ImportTaskStatus> statuses);

    /** 某空间下活跃任务数。 */
    long countByKbIdAndStatusIn(String kbId, Collection<ImportTaskStatus> statuses);

    /** 按 owner 查任务（越权判定）。 */
    Optional<KbImportTaskEntity> findByIdAndOwnerId(Long id, String ownerId);

    /** 按 traceId 查（链路排障）。 */
    Optional<KbImportTaskEntity> findFirstByTraceIdOrderByIdDesc(String traceId);

    /** 按 owner 分页（普通用户列表）。 */
    Page<KbImportTaskEntity> findByOwnerIdOrderByIdDesc(String ownerId, Pageable pageable);

    /**
     * P18：按文档 ID + 任务状态集合查任务（判定「文档是否正在导入中」）。
     *
     * @param docId    文档 ID
     * @param statuses 状态集合
     * @return 任务列表
     */
    java.util.List<KbImportTaskEntity> findByDocIdAndStatusIn(Long docId, Collection<ImportTaskStatus> statuses);

    /**
     * P19：空间源文件大小汇总（MinIO 不可用时的配额-存储量回退口径）。
     *
     * @param kbId 知识库空间 ID
     * @return 字节数（无任务时 0）
     */
    @org.springframework.data.jpa.repository.Query("SELECT COALESCE(SUM(t.fileSize), 0) "
            + "FROM KbImportTaskEntity t WHERE t.kbId = :kbId")
    long sumFileSizeByKbId(@org.springframework.data.repository.query.Param("kbId") String kbId);
}
