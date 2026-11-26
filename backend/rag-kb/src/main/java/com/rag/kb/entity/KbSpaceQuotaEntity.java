package com.rag.kb.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 知识库空间配额实体 KbSpaceQuotaEntity（P19，表 kb_space_quota）
 * ----------------------------------------------------------------------------
 * 一行 = 一个空间的自定义配额；无行时由 KbSpaceProperties 的全局默认值兜底。
 * 0 表示不限；负数按 0（不限）处理。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "kb_space_quota")
public class KbSpaceQuotaEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 知识库空间 ID（主键）。 */
    @Id
    @Column(name = "kb_id", length = 64)
    private String kbId;

    /** 文档数量上限（0=不限）。 */
    @Column(name = "max_documents")
    private Integer maxDocuments;

    /** 分片总数上限（0=不限）。 */
    @Column(name = "max_chunks")
    private Integer maxChunks;

    /** MinIO 存储字节上限（0=不限）。 */
    @Column(name = "max_storage_bytes")
    private Long maxStorageBytes;

    /** 最后修改人。 */
    @Column(name = "updated_by", length = 64)
    private String updatedBy;

    /** 更新时间。 */
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
