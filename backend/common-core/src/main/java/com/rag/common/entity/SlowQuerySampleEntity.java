package com.rag.common.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;
import org.hibernate.annotations.TenantId;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 慢查询采样实体 SlowQuerySampleEntity（P31：Flyway V18 rag_slow_query_sample）
 * ----------------------------------------------------------------------------
 * 职责：
 *   网关层在请求总耗时超过 rag.slo.sample.threshold-ms 时异步落一行采样，
 *   保存 traceId、入参、租户/空间/引擎/模型、优先级、耗时、状态码与线程栈快照，
 *   供运维按 traceId 复现 SLO 问题（/api/slo/slow-query/replay）。
 * 边界：
 *   - 采样异步化（有界队列，满即丢弃），绝不阻塞业务线程；
 *   - 查询条件必须带 tenant_id（@TenantId 自动过滤），平台跨租户查询走显式 SQL；
 *   - 表可清空，不影响任何业务表。
 */
@Data
@Entity
@Table(name = "rag_slow_query_sample")
public class SlowQuerySampleEntity {

    /** 自增主键 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** P30 所属租户（自动过滤/回填） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;

    /** 请求链路 ID */
    @Column(name = "trace_id", length = 128)
    private String traceId;

    /** 用户 */
    @Column(name = "user_id", length = 64)
    private String userId;

    /** 知识库/空间（可空） */
    @Column(name = "kb_id", length = 64)
    private String kbId;

    /** 引擎（spring-ai-alibaba / self-built） */
    @Column(name = "engine_mode", length = 64)
    private String engineMode;

    /** 模型 id（可空） */
    @Column(name = "model_id", length = 128)
    private String modelId;

    /** 优先级（0 平台/1 租户管理员/2 普通用户） */
    @Column(name = "priority")
    private Integer priority;

    /** 用户原始问题/请求入参 */
    @Column(name = "query_text", columnDefinition = "MEDIUMTEXT")
    private String queryText;

    /** 总耗时（毫秒） */
    @Column(name = "duration_ms")
    private Long durationMs;

    /** HTTP 状态码 */
    @Column(name = "status_code")
    private Integer statusCode;

    /** 错误类型（异常类名，可空） */
    @Column(name = "error_type", length = 128)
    private String errorType;

    /** 执行池：normal/slow */
    @Column(name = "pool", length = 32)
    private String pool;

    /** 是否慢请求 */
    @Column(name = "slow_flag")
    private Boolean slowFlag;

    /** 是否热点请求 */
    @Column(name = "hotkey_flag")
    private Boolean hotkeyFlag;

    /** 线程栈快照（截断） */
    @Column(name = "stack_snapshot", length = 4000)
    private String stackSnapshot;

    /** 回放次数 */
    @Column(name = "replay_count")
    private Integer replayCount = 0;

    /** 采样时间 */
    @Column(name = "create_time")
    private LocalDateTime createTime;
}
