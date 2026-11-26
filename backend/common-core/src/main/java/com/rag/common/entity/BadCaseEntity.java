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
 * 坏例实体 BadCaseEntity（契约 §6：bad_cases 表，字段逐一对应 init.sql）
 * ----------------------------------------------------------------------------
 * 职责：
 *   登记 Agent 链路中的异常/低质案例，供事后复盘与评测回归：
 *     ZERO_HIT    —— 检索零命中仍作答（或该拒答而未拒答）
 *     TOOL_ERROR  —— 工具执行异常
 *     LLM_ERROR   —— LLM 调用失败/超时
 *     OVERSCOPE   —— 越权/超范围请求
 *
 * 演示代码（Demo）：规则由 BadCaseService 在链路关键节点硬编码触发；
 * 生产推荐写法（Prod）：
 *   - 坏例打分引入人工标注闭环（一线点赞/点踩 → 入 bad_cases）；
 *   - 坏例与评测集联动（修复后自动从评测集剔除），接 BI 看板做趋势监控。
 */
@Data
@Entity
@Table(name = "bad_cases")
public class BadCaseEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 坏例 ID（自增主键） */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "bad_case_id")
    private Long badCaseId;

    /** 触发坏例的用户问题 */
    @Column(name = "question", length = 1024, nullable = false)
    private String question;

    /** 坏例类型：ZERO_HIT / TOOL_ERROR / LLM_ERROR / OVERSCOPE */
    @Column(name = "type", length = 64)
    private String type;

    /** 详情（命中数、异常堆栈摘要、期望 vs 实际等） */
    @Column(name = "detail", columnDefinition = "MEDIUMTEXT NOT NULL")
    private String detail;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
