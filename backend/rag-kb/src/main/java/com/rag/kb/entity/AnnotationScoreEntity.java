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
 * 标注打分明细（P23，表 rag_annotation_score）：样本 × 标注人唯一，重复提交覆盖。
 * 三维 1~5 分：召回完整性 / 结果精准度 / 答案有用性；可标记坏样本
 * （HALLUCINATION 幻觉 / IRRELEVANT 无关 / MISSING_DOC 缺文档）。
 */
@Data
@Entity
@Table(name = "rag_annotation_score", indexes = {
        @Index(name = "idx_score_sample", columnList = "sample_id"),
        @Index(name = "idx_score_annotator", columnList = "annotator")
}, uniqueConstraints = {
        @UniqueConstraint(name = "uk_score_sample_annotator", columnNames = {"sample_id", "annotator"})
})
public class AnnotationScoreEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "score_id")
    private Long scoreId;

    /** 工单 ID（可空，历史/直接打分）。 */
    @Column(name = "ticket_id")
    private Long ticketId;

    /** 样本 ID。 */
    @Column(name = "sample_id", nullable = false)
    private Long sampleId;

    /** 标注人。 */
    @Column(name = "annotator", length = 64, nullable = false)
    private String annotator;

    /** 召回完整性 1~5。 */
    @Column(name = "recall_score", nullable = false)
    private Integer recallScore;

    /** 结果精准度 1~5。 */
    @Column(name = "precision_score", nullable = false)
    private Integer precisionScore;

    /** 答案有用性 1~5。 */
    @Column(name = "usefulness_score", nullable = false)
    private Integer usefulnessScore;

    /** 标注备注。 */
    @Column(name = "remark", length = 500)
    private String remark;

    /** 是否坏样本。 */
    @Column(name = "bad_sample", nullable = false)
    private Boolean badSample;

    /** 坏样本类型：HALLUCINATION / IRRELEVANT / MISSING_DOC。 */
    @Column(name = "bad_type", length = 32)
    private String badType;

    /** 提交时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
