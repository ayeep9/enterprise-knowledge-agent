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
 * 评估任务实体（P23，表 rag_evaluation_task）：一个任务对应一个空间（可选实验）。
 * status=ACTIVE 可继续分配工单；STOPPED 后不再受理新工单（存量可读）。
 */
@Data
@Entity
@Table(name = "rag_evaluation_task", indexes = {
        @Index(name = "idx_eval_task_kb", columnList = "kb_id, status")
})
public class EvaluationTaskEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "task_id")
    private Long taskId;

    /** 任务名。 */
    @Column(name = "task_name", length = 128, nullable = false)
    private String taskName;

    /** 知识库空间 ID。 */
    @Column(name = "kb_id", length = 64, nullable = false)
    private String kbId;

    /** 关联实验 ID（可空=只看基线；用于 A/B 对比报表）。 */
    @Column(name = "exp_id", length = 64)
    private String expId;

    /** 状态：ACTIVE / STOPPED。 */
    @Column(name = "status", length = 16, nullable = false)
    private String status;

    /** 样本上限（绑定样本时截断）。 */
    @Column(name = "sample_limit")
    private Integer sampleLimit;

    /** 备注。 */
    @Column(name = "note", length = 500)
    private String note;

    /** 创建人。 */
    @Column(name = "created_by", length = 64)
    private String createdBy;

    /** 创建时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** 更新时间。 */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
