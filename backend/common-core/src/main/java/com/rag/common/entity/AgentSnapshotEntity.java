package com.rag.common.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 会话快照实体 AgentSnapshotEntity（P26：Flyway V14 rag_agent_snapshot）
 * ----------------------------------------------------------------------------
 * 职责：
 *   SpringAI Alibaba 主引擎触发高危工具时，把「当前会话上下文 + 待执行工具 + 审批单」
 *   冻结成一行快照，用于审批期间的会话挂起与审批后的上下文恢复。
 * 设计边界：
 *   - 快照只服务于 HITL 挂起/恢复，不替代 sessions / chat_messages 业务持久化；
 *   - 快照按 task_id 唯一（一个 Agent 任务一份快照），审批通过/拒绝后置终态；
 *   - messages_json 保存 SpringAI 侧对话记忆（role/content 数组），恢复时重放。
 */
@Data
@Entity
@Table(name = "rag_agent_snapshot")
public class AgentSnapshotEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 快照 ID（自增主键） */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "snapshot_id")
    private Long snapshotId;

    /** Agent 任务 ID（= traceId，与 approvals.task_id 对齐，唯一） */
    @Column(name = "task_id", length = 128, nullable = false, unique = true)
    private String taskId;

    /** 会话 ID */
    @Column(name = "session_id")
    private Long sessionId;

    /** 会话所属用户 */
    @Column(name = "user_id", length = 64)
    private String userId;

    /** 产生快照的引擎：spring-ai-alibaba / self-built */
    @Column(name = "engine", length = 64, nullable = false)
    private String engine = "spring-ai-alibaba";

    /** 快照状态：PENDING_APPROVAL / APPROVED / REJECTED / RESUMED / EXPIRED */
    @Column(name = "status", length = 32, nullable = false)
    private String status = "PENDING_APPROVAL";

    /** 用户原始问题 */
    @Column(name = "query_text", columnDefinition = "MEDIUMTEXT")
    private String queryText;

    /** SpringAI 对话记忆快照（JSON 数组：[{"role":"user","content":"…"}]） */
    @Column(name = "messages_json", columnDefinition = "MEDIUMTEXT")
    private String messagesJson;

    /** 待审批工具名（如 delete_doc） */
    @Column(name = "pending_tool", length = 128)
    private String pendingTool;

    /** 待审批工具参数（JSON） */
    @Column(name = "pending_args", columnDefinition = "MEDIUMTEXT")
    private String pendingArgs;

    /** 关联审批单 ID */
    @Column(name = "approval_id")
    private Long approvalId;

    /** 恢复执行次数（防止重复续跑） */
    @Column(name = "resume_count")
    private Integer resumeCount = 0;

    /** 恢复/终止后的最终回答 */
    @Column(name = "final_answer", columnDefinition = "MEDIUMTEXT")
    private String finalAnswer;

    /** 创建时间 */
    @Column(name = "create_time")
    private LocalDateTime createTime;

    /** 更新时间 */
    @Column(name = "update_time")
    private LocalDateTime updateTime;

    /** 乐观锁版本号（审批并发恢复兜底） */
    @Version
    @Column(name = "version")
    private Long version;
}
