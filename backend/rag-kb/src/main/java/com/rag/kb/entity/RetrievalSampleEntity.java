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
 * 检索样本实体 RetrievalSampleEntity（P23，表 rag_retrieval_sample）
 * ----------------------------------------------------------------------------
 * 一条样本 = 一次真实检索的「可复现快照」：
 *   query / 向量+BM25 原始召回 / 融合结果 topN / 策略签名 / 实验签名 /
 *   实验分组 / 缓存命中状态 / traceId / 耗时 / 命中片数。
 * 写入完全异步：主链路只做「采样判定 + 入队」，DB 由单线程消费者落库。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "rag_retrieval_sample", indexes = {
        @Index(name = "idx_sample_kb_time", columnList = "kb_id, created_at"),
        @Index(name = "idx_sample_task", columnList = "task_id"),
        @Index(name = "idx_sample_exp", columnList = "exp_id, version"),
        @Index(name = "idx_sample_source", columnList = "source, created_at"),
        @Index(name = "idx_sample_session", columnList = "session_id"),
        @Index(name = "idx_sample_mining", columnList = "mining_label"),
        @Index(name = "idx_sample_export", columnList = "export_batch_id")
})
public class RetrievalSampleEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "sample_id")
    private Long sampleId;

    /** 所属评估任务（null=未绑定，创建任务时批量回填）。 */
    @Column(name = "task_id")
    private Long taskId;

    /** 知识库空间 ID。 */
    @Column(name = "kb_id", length = 64)
    private String kbId;

    /** 实验 ID（基线为 baseline）。 */
    @Column(name = "exp_id", length = 64)
    private String expId;

    /** 实验版本名（基线为 baseline）。 */
    @Column(name = "version", length = 64)
    private String version;

    /** 用户问句（截断 1000 字符）。 */
    @Column(name = "query_text", length = 1000, nullable = false)
    private String queryText;

    /** 融合策略签名（P21，可复现当时的策略/权重）。 */
    @Column(name = "strategy_sig", length = 64)
    private String strategySig;

    /** 实验签名（P22，可复现实验分组；基线为 null）。 */
    @Column(name = "experiment_sig", length = 64)
    private String experimentSig;

    /** 缓存状态：HIT_L1 / HIT_L2 / MISS / BYPASS。 */
    @Column(name = "cache_status", length = 16)
    private String cacheStatus;

    /** 链路 traceId（可关联审计/日志）。 */
    @Column(name = "trace_id", length = 64)
    private String traceId;

    /** 检索耗时（毫秒）。 */
    @Column(name = "latency_ms")
    private Integer latencyMs;

    /** 命中片数（final topN）。 */
    @Column(name = "hit_count")
    private Integer hitCount;

    /** 原始召回（JSON：vector[]/bm25[]）。 */
    @Lob
    @Column(name = "recall_json")
    private String recallJson;

    /** 融合结果（JSON：topN 分片元信息 + 正文）。 */
    @Lob
    @Column(name = "fused_json")
    private String fusedJson;

    /** 采样时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** 样本来源（P24）：AUTO_SAMPLE=自动采样 / USER_FEEDBACK=用户反馈回流。 */
    @Column(name = "source", length = 24)
    private String source;

    /** 反馈类型（P24，仅 USER_FEEDBACK）：IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR。 */
    @Column(name = "feedback_type", length = 24)
    private String feedbackType;

    /** 反馈所属会话（P24，字符串存储兼容内存会话）。 */
    @Column(name = "session_id", length = 64)
    private String sessionId;

    /** 反馈所属消息（P24）。 */
    @Column(name = "message_id", length = 128)
    private String messageId;

    /** 反馈提交人（P24）。 */
    @Column(name = "feedback_operator", length = 64)
    private String operator;

    /** P29 难例标签（逗号分隔，可多标签：ZERO_RECALL/LOW_SCORE/HALLUCINATION/AB_DIVERGENCE）。 */
    @Column(name = "mining_label", length = 128)
    private String miningLabel;

    /** P29 难例等级：CRITICAL / HIGH / MEDIUM（null=非难例）。 */
    @Column(name = "mining_level", length = 16)
    private String miningLevel;

    /** P29 导出批次 ID（同批导出的样本共享，用于回查 CSV 清单）。 */
    @Column(name = "export_batch_id", length = 64)
    private String exportBatchId;
}
