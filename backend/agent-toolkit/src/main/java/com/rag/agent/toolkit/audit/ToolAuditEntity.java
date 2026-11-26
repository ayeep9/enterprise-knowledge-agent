package com.rag.agent.toolkit.audit;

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
 * ============================================================================
 * 工具调用审计实体 ToolAuditEntity（P12，表 agent_tool_audit）
 * ----------------------------------------------------------------------------
 * 一行 = 一次工具调用（成功/失败都写）：调用人、工具、入参/出参摘要（落库前已脱敏）、
 * 耗时、结果、异常类型、链路与会话 ID。
 *
 * 与 P3 tool_records 的分工：
 *   - tool_records 是 Agent 全链路留痕（含检索/审批等，业务视角）；
 *   - agent_tool_audit 是工具中心审计（含限流/权限/开关拦截的失败调用，安全审计视角）。
 * 两表并存，互不改写；P12 不修改 tool_records 结构。
 *
 * 索引：user_id、tool_name、create_time（单列 + 组合），由 Flyway V6 建。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "agent_tool_audit", indexes = {
        @Index(name = "idx_audit_user_time", columnList = "user_id, create_time"),
        @Index(name = "idx_audit_tool_time", columnList = "tool_name, create_time"),
        @Index(name = "idx_audit_create_time", columnList = "create_time")
})
public class ToolAuditEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 链路 ID（MDC traceId）。 */
    @Column(name = "trace_id", length = 64)
    private String traceId;

    /** 会话 ID（可空）。 */
    @Column(name = "session_id")
    private Long sessionId;

    /** 工具标识（LangChain4j @Tool 名）。 */
    @Column(name = "tool_name", nullable = false, length = 64)
    private String toolName;

    /** 调用人（UserContext）。 */
    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    /** 结果：true=成功，false=失败（含参数非法/无权限/限流/工具关闭）。 */
    @Column(name = "success", nullable = false)
    private Boolean success;

    /** 异常类型（INVALID_ARGUMENT/FORBIDDEN/RATE_LIMITED/TOOL_DISABLED/...；成功为空）。 */
    @Column(name = "error_type", length = 32)
    private String errorType;

    /** 异常信息（脱敏，成功为空）。 */
    @Column(name = "error_message", length = 500)
    private String errorMessage;

    /** 入参摘要（已脱敏 + 截断）。 */
    @Column(name = "input_summary", length = 500)
    private String inputSummary;

    /** 出参摘要（已脱敏 + 截断）。 */
    @Column(name = "output_summary", length = 1000)
    private String outputSummary;

    /** 耗时（毫秒）。 */
    @Column(name = "latency_ms")
    private Integer latencyMs;

    /** 发生时间。 */
    @Column(name = "create_time", nullable = false)
    private LocalDateTime createTime;
}
