package com.rag.kb.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 导入任务实体 KbImportTaskEntity（P17，表 kb_import_task）
 * ----------------------------------------------------------------------------
 * 状态机：PENDING → UPLOADED → PARSING → CHUNKING → EMBEDDING → SUCCESS
 *         任意阶段可重试异常 → UPLOADED（retryCount+1，经 TTL 重试队列重返）
 *         重试耗尽 → DEAD（进死信，可人工重推）
 *         不可重试异常（格式非法/解析为空/文件损坏）→ FAILED（不进重试）
 * ============================================================================
 */
@Data
@Entity
@Table(name = "kb_import_task", indexes = {
        @Index(name = "idx_kb_task_owner", columnList = "owner_id, id"),
        @Index(name = "idx_kb_task_status", columnList = "status, id"),
        @Index(name = "idx_kb_task_trace", columnList = "trace_id"),
        @Index(name = "idx_kb_task_kb", columnList = "kb_id, id")
})
public class KbImportTaskEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 知识库空间 ID。 */
    @Column(name = "kb_id", nullable = false, length = 64)
    private String kbId;

    /** 上传者。 */
    @Column(name = "owner_id", nullable = false, length = 64)
    private String ownerId;

    /** 原始文件名。 */
    @Column(name = "filename", length = 512)
    private String filename;

    /** 标题（缺省取文件名）。 */
    @Column(name = "title", length = 512)
    private String title;

    /** MinIO 对象名（源文件）。 */
    @Column(name = "object_name", length = 1024)
    private String objectName;

    /** 内容类型。 */
    @Column(name = "content_type", length = 128)
    private String contentType;

    /** 文件大小（字节）。 */
    @Column(name = "file_size")
    private Long fileSize;

    /** 全链路追踪 ID。 */
    @Column(name = "trace_id", length = 64)
    private String traceId;

    /** 任务状态。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private ImportTaskStatus status = ImportTaskStatus.PENDING;

    /** 异常分类（INVALID_FORMAT / PARSE_FAILED / MILVUS_UNAVAILABLE / ...）。 */
    @Column(name = "error_type", length = 64)
    private String errorType;

    /** 失败原因（截断）。 */
    @Column(name = "error_msg", length = 1000)
    private String errorMsg;

    /** 已重试次数（首次失败后 +1）。 */
    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    /** 处理成功后生成的文档 ID。 */
    @Column(name = "doc_id")
    private Long docId;

    /** 分片总数（分片阶段写入）。 */
    @Column(name = "chunk_total", nullable = false)
    private int chunkTotal;

    /** 成功入库分片数。 */
    @Column(name = "chunk_done", nullable = false)
    private int chunkDone;

    /** 创建时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** 更新时间。 */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /** 终态时间。 */
    @Column(name = "finished_at")
    private LocalDateTime finishedAt;
}
