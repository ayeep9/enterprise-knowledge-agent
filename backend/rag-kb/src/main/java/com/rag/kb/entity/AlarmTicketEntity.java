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
 * 告警工单实体 AlarmTicketEntity（P25，表 rag_alarm_ticket，Flyway V13）
 * ----------------------------------------------------------------------------
 * 一行 = 一条规则命中的可追踪工单：
 *   触发规则/根因/阈值/当前值/指标快照/样本快照（可离线复现）+ 状态流转
 *   （OPEN → SILENCED | RESOLVED）+ 静默截止 + 处理人与备注。
 * 去噪：同空间同根因在 dedupe 窗口内只保留一条 OPEN，重复命中累加 repeatCount。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "rag_alarm_ticket", indexes = {
        @Index(name = "idx_alarm_space_time", columnList = "space_id, create_time"),
        @Index(name = "idx_alarm_status_time", columnList = "status, create_time"),
        @Index(name = "idx_alarm_root_cause", columnList = "root_cause_type, create_time")
})
public class AlarmTicketEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "ticket_id")
    private Long ticketId;

    /** 空间 ID（全局规则为 __global__）。 */
    @Column(name = "space_id", nullable = false, length = 64)
    private String spaceId;

    /** 实验 ID（可空）。 */
    @Column(name = "exp_id", length = 64)
    private String expId;

    /** 实验版本（可空）。 */
    @Column(name = "exp_version", length = 64)
    private String expVersion;

    /** 融合策略签名（可空）。 */
    @Column(name = "strategy_sig", length = 64)
    private String strategySig;

    /** 根因分类（RootCauseType 名称）。 */
    @Column(name = "root_cause_type", nullable = false, length = 32)
    private String rootCauseType;

    /** 触发规则名（细粒度）。 */
    @Column(name = "trigger_rule", nullable = false, length = 64)
    private String triggerRule;

    /** 触发阈值。 */
    @Column(name = "threshold_value")
    private Double thresholdValue;

    /** 当前指标值。 */
    @Column(name = "current_value")
    private Double currentValue;

    /** 指标快照 JSON。 */
    @Lob
    @Column(name = "metric_json")
    private String metricJson;

    /** 样本快照 JSON（sampleId/traceId/query）。 */
    @Lob
    @Column(name = "sample_snapshot")
    private String sampleSnapshot;

    /** 状态 OPEN/SILENCED/RESOLVED。 */
    @Column(name = "status", nullable = false, length = 16)
    private String status;

    /** 处理人/静默操作人。 */
    @Column(name = "operator", length = 64)
    private String operator;

    /** 创建时间。 */
    @Column(name = "create_time", nullable = false)
    private LocalDateTime createTime;

    /** 最近一次命中时间。 */
    @Column(name = "last_seen_time")
    private LocalDateTime lastSeenTime;

    /** 更新时间。 */
    @Column(name = "update_time")
    private LocalDateTime updateTime;

    /** 静默截止时间（SILENCED 期间同空间同根因不再开单）。 */
    @Column(name = "silence_until")
    private LocalDateTime silenceUntil;

    /** 处理完成时间。 */
    @Column(name = "resolved_at")
    private LocalDateTime resolvedAt;

    /** 处理备注。 */
    @Column(name = "handle_note", length = 500)
    private String handleNote;

    /** 合并次数（1=首次）。 */
    @Column(name = "repeat_count")
    private Integer repeatCount;

    /** 推送状态 PENDING/PUSHED/FAILED/SKIPPED。 */
    @Column(name = "push_state", length = 16)
    private String pushState;
}
