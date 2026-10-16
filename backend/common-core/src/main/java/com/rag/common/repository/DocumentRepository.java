package com.rag.common.repository;

import com.rag.common.entity.DocEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * 文档元数据 Repository（P3 项9：全部业务可见查询过滤 deleted_at IS NULL）。
 */
public interface DocumentRepository extends JpaRepository<DocEntity, Long> {

    /**
     * 按 owner 查询其「未删除」文档列表（GET /api/docs 数据源；P3 起排除回收站文档）。
     *
     * @param ownerId 上传者 ID
     * @return 未删除文档列表（按创建时间倒序）
     */
    List<DocEntity> findByOwnerIdAndDeletedAtIsNullOrderByCreatedAtDesc(String ownerId);

    /**
     * P3 项9：回收站列表——某 owner 已软删（deleted_at 非空）的文档，分页。
     *
     * @param ownerId  上传者 ID
     * @param pageable 分页参数
     * @return 回收站文档（按删除时间倒序）
     */
    List<DocEntity> findByOwnerIdAndDeletedAtIsNotNullOrderByDeletedAtDesc(String ownerId, Pageable pageable);

    /**
     * P3 项9：回收站计数（列表分页 total）。
     *
     * @param ownerId 上传者 ID
     * @return 回收站文档数
     */
    long countByOwnerIdAndDeletedAtIsNotNull(String ownerId);

    /**
     * P3 项9：从候选 doc_id 集合中滤掉已软删的（ChatService 构建可见集用——
     * 软删文档即使权限行还在，也不得进入 Milvus filter / BM25 可见集合）。
     *
     * @param ids 候选 doc_id 集合
     * @return 其中 deleted_at IS NULL 的 doc_id 列表
     */
    @Query("SELECT d.docId FROM DocEntity d WHERE d.docId IN :ids AND d.deletedAt IS NULL")
    List<Long> findNonDeletedDocIds(@Param("ids") Collection<Long> ids);

    /**
     * P3 项9：定时清理——查找删除时间早于 cutoff 的全部软删文档（系统级 purge，不分 owner）。
     *
     * @param cutoff 截止时间（now - retentionDays）
     * @return 过期软删文档列表
     */
    List<DocEntity> findByDeletedAtIsNotNullAndDeletedAtBefore(LocalDateTime cutoff);
}
