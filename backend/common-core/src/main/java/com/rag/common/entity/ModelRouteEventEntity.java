package com.rag.common.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 模型路由审计事件 ModelRouteEventEntity（P28：表 rag_model_route_event，Flyway V15）
 * ----------------------------------------------------------------------------
 * 只记录状态迁移/人工操作等低频事件（熔断开合、手动切流、健康转 DOWN），
 * 不记录每次调用的路由决策（那是指标与日志的职责，避免审计表膨胀）。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "rag_model_route_event")
public class ModelRouteEventEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 事件类型：CIRCUIT_OPEN / CIRCUIT_CLOSE / CIRCUIT_HALF_OPEN / MANUAL_SWITCH / HEALTH_DOWN。 */
    @Column(name = "event_type", nullable = false, length = 32)
    private String eventType;

    /** 引擎名。 */
    @Column(name = "engine_mode", nullable = false, length = 32)
    private String engineMode;

    /** 模型 id。 */
    @Column(name = "model_id", length = 64)
    private String modelId;

    /** 事件详情（原因/操作人）。 */
    @Lob
    @Column(name = "detail")
    private String detail;

    /** 链路 id。 */
    @Column(name = "trace_id", length = 64)
    private String traceId;

    /** 事件时间。 */
    @Column(name = "create_time", nullable = false)
    private LocalDateTime createTime;
}
