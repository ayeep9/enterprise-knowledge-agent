package com.rag.kb.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 文档版本快照实体 KbDocSnapshotEntity（P18，表 kb_doc_snapshot）
 * ----------------------------------------------------------------------------
 * 只存「源文件副本」的 MinIO 路径与元信息，不复制向量：
 *   覆盖上传 / 回滚前生成快照 → object_name 指向 kb/{kbId}/{docId}/snapshots/...；
 *   回滚 = 把快照对象复制为新的源对象 → 复用 P17 导入流水线做一次增量向量化。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "kb_doc_snapshot", indexes = {
        @Index(name = "idx_kb_snapshot_doc", columnList = "doc_id, version"),
        @Index(name = "idx_kb_snapshot_kb", columnList = "kb_id")
})
public class KbDocSnapshotEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "snapshot_id")
    private Long snapshotId;

    /** 文档 ID。 */
    @Column(name = "doc_id", nullable = false)
    private Long docId;

    /** 知识库空间 ID（排障/隔离用）。 */
    @Column(name = "kb_id", length = 64)
    private String kbId;

    /** 版本号（自 1 递增，与 documents.current_version 对应）。 */
    @Column(name = "version", nullable = false)
    private Integer version;

    /** 快照对象名（MinIO key，独立路径不覆盖源文件）。 */
    @Column(name = "object_name", length = 1024, nullable = false)
    private String objectName;

    /** 原始文件名。 */
    @Column(name = "filename", length = 512)
    private String filename;

    /** 文件大小（字节）。 */
    @Column(name = "file_size")
    private Long fileSize;

    /** 内容类型。 */
    @Column(name = "content_type", length = 128)
    private String contentType;

    /** 生成原因：OVERWRITE / ROLLBACK。 */
    @Column(name = "reason", length = 32)
    private String reason;

    /** 操作人。 */
    @Column(name = "created_by", length = 64)
    private String createdBy;

    /** 创建时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
