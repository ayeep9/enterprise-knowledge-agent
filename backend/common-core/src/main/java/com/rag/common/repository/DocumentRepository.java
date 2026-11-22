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

    // ==========================================================================
    // P18：知识库回收站 / 版本快照 / 双索引清理状态
    // ==========================================================================

    /**
     * P18：按知识库空间查回收站（deleted_at 非空），分页、按删除时间倒序。
     *
     * @param kbId     知识库空间 ID
     * @param pageable 分页
     * @return 回收站文档
     */
    List<DocEntity> findByKbIdAndDeletedAtIsNotNullOrderByDeletedAtDesc(String kbId, Pageable pageable);

    /**
     * P18：按知识库空间统计回收站数量。
     *
     * @param kbId 知识库空间 ID
     * @return 数量
     */
    long countByKbIdAndDeletedAtIsNotNull(String kbId);

    /**
     * P18：TTL 清理——按删除时间升序取一批过期软删文档（分批硬删）。
     *
     * @param cutoff   截止时间
     * @param pageable 批量上限
     * @return 过期文档
     */
    List<DocEntity> findByDeletedAtIsNotNullAndDeletedAtBeforeOrderByDeletedAtAsc(LocalDateTime cutoff,
                                                                                  Pageable pageable);

    /**
     * P18：双索引清理失败、待重试的回收站文档。
     *
     * @param cleanState 清理状态（CLEAN_FAILED）
     * @param pageable   批量上限
     * @return 待重试文档
     */
    List<DocEntity> findByCleanStateAndDeletedAtIsNotNull(String cleanState, Pageable pageable);

    /**
     * P18：某 owner 在指定知识库空间内的回收站文档（普通用户列表用），分页、按删除时间倒序。
     *
     * @param ownerId  上传者
     * @param kbId     知识库空间 ID
     * @param pageable 分页
     * @return 回收站文档
     */
    List<DocEntity> findByOwnerIdAndKbIdAndDeletedAtIsNotNullOrderByDeletedAtDesc(String ownerId, String kbId,
                                                                                 Pageable pageable);

    /**
     * P18：某 owner 在指定知识库空间内的回收站数量。
     *
     * @param ownerId 上传者
     * @param kbId    知识库空间 ID
     * @return 数量
     */
    long countByOwnerIdAndKbIdAndDeletedAtIsNotNull(String ownerId, String kbId);

    /**
     * P18：全局回收站总数（status 展示用）。
     *
     * @return 软删文档数
     */
    long countByDeletedAtIsNotNull();

    /**
     * P18：按清理状态计数（CLEAN_FAILED 监控用）。
     *
     * @param cleanState 清理状态
     * @return 数量
     */
    long countByCleanState(String cleanState);

    // ==========================================================================
    // P19：空间配额统计（文档数 / 分片数 / 空间内文档列举）
    // ==========================================================================

    /**
     * P19：空间内「未删除」文档数（配额-文档数指标）。
     *
     * @param kbId 知识库空间 ID
     * @return 文档数
     */
    long countByKbIdAndDeletedAtIsNull(String kbId);

    /**
     * P19：空间内「未删除」文档的分片总数（配额-分片数指标，与 Milvus 向量行一一对应）。
     *
     * @param kbId 知识库空间 ID
     * @return 分片总数（无文档时 0）
     */
    @Query("SELECT COALESCE(SUM(d.chunkCount), 0) FROM DocEntity d "
            + "WHERE d.kbId = :kbId AND d.deletedAt IS NULL")
    long sumChunkCountByKbId(@Param("kbId") String kbId);

    /**
     * P19：空间内未删除文档列表（空间软删除时批量移入回收站）。
     *
     * @param kbId 知识库空间 ID
     * @return 文档列表
     */
    List<DocEntity> findByKbIdAndDeletedAtIsNull(String kbId);
}
