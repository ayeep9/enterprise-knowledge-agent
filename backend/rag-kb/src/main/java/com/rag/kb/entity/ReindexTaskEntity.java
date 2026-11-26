package com.rag.kb.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 重索引任务实体 ReindexTaskEntity（P29，表 rag_reindex_task）
 * ----------------------------------------------------------------------------
 * 幂等键 = kbId + windowFingerprint（窗口指纹），冷却期内不重复触发。
 * 状态机：PENDING → RUNNING → SUCCESS / FAILED；PENDING/RUNNING 可被 CANCELLED。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "rag_reindex_task", indexes = {
        @Index(name = "idx_reindex_kb_status", columnList = "kb_id, status"),
        @Index(name = "idx_reindex_fingerprint", columnList = "kb_id, window_fingerprint")
})
public class ReindexTaskEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "task_id")
    private Long taskId;

    /** 知识库空间。 */
    @Column(name = "kb_id", length = 64, nullable = false)
    private String kbId;

    /** 触发原因：AUTO_BAD_RATE / MANUAL。 */
    @Column(name = "reason", length = 32)
    private String reason;

    /** 幂等窗口指纹（kbId + 窗口起点 + 阈值）。 */
    @Column(name = "window_fingerprint", length = 128)
    private String windowFingerprint;

    /** 触发时的难例快照（JSON：sampleIds/count/badRate）。 */
    @Lob
    @Column(name = "sample_snapshot")
    private String sampleSnapshot;

    /** PENDING/RUNNING/SUCCESS/FAILED/CANCELLED。 */
    @Column(name = "status", length = 16, nullable = false)
    private String status;

    /** 计划重建文档数。 */
    @Column(name = "doc_total")
    private Integer docTotal;

    /** 已完成文档数。 */
    @Column(name = "doc_done")
    private Integer docDone;

    /** 结果详情（失败文档/摘要）。 */
    @Column(name = "detail", length = 1000)
    private String detail;

    /** 操作人（AUTO 为 system）。 */
    @Column(name = "operator", length = 64)
    private String operator;

    /** 冷却截止时间（终态后写入）。 */
    @Column(name = "cooldown_until")
    private LocalDateTime cooldownUntil;

    /** 创建时间。 */
    @Column(name = "create_time", nullable = false)
    private LocalDateTime createTime;

    /** 更新时间。 */
    @Column(name = "update_time", nullable = false)
    private LocalDateTime updateTime;
}
