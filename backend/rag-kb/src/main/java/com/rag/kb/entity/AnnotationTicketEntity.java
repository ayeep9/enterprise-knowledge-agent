package com.rag.kb.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 标注工单实体（P23，表 rag_annotation_ticket）：样本 × 标注人唯一。
 * 一条样本可分配多人（多人打分取均值），工单状态 PENDING / SUBMITTED。
 */
@Data
@Entity
@Table(name = "rag_annotation_ticket", indexes = {
        @Index(name = "idx_ticket_task", columnList = "task_id, status"),
        @Index(name = "idx_ticket_assignee", columnList = "assignee, status")
}, uniqueConstraints = {
        @UniqueConstraint(name = "uk_ticket_sample_assignee", columnNames = {"sample_id", "assignee"})
})
public class AnnotationTicketEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "ticket_id")
    private Long ticketId;

    /** 所属评估任务。 */
    @Column(name = "task_id", nullable = false)
    private Long taskId;

    /** 样本 ID。 */
    @Column(name = "sample_id", nullable = false)
    private Long sampleId;

    /** 标注人。 */
    @Column(name = "assignee", length = 64, nullable = false)
    private String assignee;

    /** 分配人。 */
    @Column(name = "assigner", length = 64)
    private String assigner;

    /** 状态：PENDING / SUBMITTED。 */
    @Column(name = "status", length = 16, nullable = false)
    private String status;

    /** 创建时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** 更新时间。 */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
