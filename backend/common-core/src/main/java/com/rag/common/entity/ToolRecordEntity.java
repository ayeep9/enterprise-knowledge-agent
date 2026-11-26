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
 * 工具调用留痕实体 ToolRecordEntity（契约 §6：tool_records 表）
 * ----------------------------------------------------------------------------
 * 职责：
 *   Agent 每执行一次工具（含子代理内部的检索/天气调用）落一行审计记录，
 *   支撑可观测排查：按 traceId 串起一次问答的全部工具调用与耗时。
 *
 * 演示代码（Demo）：同步落库，input/output 全文截断到 2KB；
 * 生产推荐写法（Prod）：
 *   - 工具留痕改异步批量写（Disruptor/MQ），不阻塞主链路；
 *   - 接 Micrometer 把 latencyMs 直方图暴露到 /actuator/prometheus；
 *   - input 中的敏感参数（docId 之外的 PII）做脱敏。
 */
@Data
@Entity
@Table(name = "tool_records")
public class ToolRecordEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 记录 ID（自增主键） */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "record_id")
    private Long recordId;

    /** 链路追踪 ID（MDC traceId，契约 §6：与日志 traceId 一致） */
    @Column(name = "trace_id", length = 128, nullable = false)
    private String traceId;

    /** 所属会话 ID */
    @Column(name = "session_id")
    private Long sessionId;

    /** 工具名（knowledge_retrieval / weather_forecast / delete_doc ...） */
    @Column(name = "tool_name", length = 128, nullable = false)
    private String toolName;

    /** 入参（JSON 文本摘要） */
    @Column(name = "input", columnDefinition = "MEDIUMTEXT NOT NULL")
    private String input;

    /** 出参（JSON 文本摘要） */
    @Column(name = "output", columnDefinition = "MEDIUMTEXT NOT NULL")
    private String output;

    /** 工具执行耗时（毫秒） */
    @Column(name = "latency_ms", nullable = false)
    private long latencyMs;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
