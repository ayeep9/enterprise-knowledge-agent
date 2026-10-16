package com.rag.common.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 文档元数据实体（契约 §6：documents）
 * ----------------------------------------------------------------------------
 * 状态机：PROCESSING → PROCESSED / FAILED。
 * 文件本体存 MinIO（file_path = objectName），本表只存元数据。
 */
@Data
@Entity
@Table(name = "documents")
public class DocEntity {

    /** 文档 ID（自增主键，与 Milvus chunk 行 doc_id 对应） */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "doc_id")
    private Long docId;

    /** 文档标题（缺省取文件名） */
    @Column(name = "title", length = 512)
    private String title;

    /** 原始文件名 */
    @Column(name = "filename", length = 512)
    private String filename;

    /** MinIO 对象路径 */
    @Column(name = "file_path", length = 1024)
    private String filePath;

    /** 上传者（owner） */
    @Column(name = "owner_id", length = 64)
    private String ownerId;

    /** 处理状态：PROCESSING/PROCESSED/FAILED */
    @Column(name = "status", length = 32)
    private String status;

    /** 分片数量 */
    @Column(name = "chunk_count")
    private Integer chunkCount = 0;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    // ===== P3 项9：软删除回收站字段（NULL = 未删除；非空 = 在回收站，检索/列表不可见） =====

    /** 软删除时间（NULL=未删除；非空=已移入回收站，保留 rag.recycle.retention-days 天后可 purge） */
    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;

    /** 软删除操作人 user_id */
    @Column(name = "deleted_by", length = 64)
    private String deletedBy;

    /** 软删除原因（可选备注） */
    @Column(name = "deleted_reason", length = 255)
    private String deletedReason;
}
