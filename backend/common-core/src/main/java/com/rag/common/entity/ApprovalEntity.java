package com.rag.common.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Data;
import org.hibernate.annotations.TenantId;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 人工审批实体 ApprovalEntity（契约 §6：approvals 表，字段逐一对应 init.sql）
 * ----------------------------------------------------------------------------
 * 职责：
 *   承载 HITL（Human-In-The-Loop）高危工具审批单：Agent 判定要执行高危工具时
 *   先落一行 PENDING 审批单，状态机挂起在 WAITING_APPROVAL；审批人 approve/reject
 *   后据此恢复或终止 Agent 任务。
 *
 * 状态流转：PENDING → APPROVED / REJECTED（终态）。
 *
 * 演示代码（Demo）：审批单就是一条 MySQL 记录，轮询 pending 列表驱动演示；
 * 生产推荐写法（Prod）：
 *   - 审批通过消息走 WebSocket/邮件/IM 通知，审批单加乐观锁防并发审批；
 *   - 审批操作写审计日志，approve 后的任务恢复改为异步任务队列执行；
 *   - params 用 JSON 列（MySQL JSON 类型）并加参数级签名，防止审批单被篡改后执行。
 */
@Data
@Entity
@Table(name = "approvals")
public class ApprovalEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 审批单 ID（自增主键） */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "approval_id")
    private Long approvalId;

    /** 关联 Agent 任务 ID（= traceId，对应 Redis key agent:ctx:{taskId}） */
    @Column(name = "task_id", length = 128)
    private String taskId;

    /** 关联会话 ID（P30 审批审计需要按会话串联，V19 新增列，历史行为 null） */
    @Column(name = "session_id")
    private Long sessionId;

    /** 待审批动作（= 高危工具名，如 delete_doc） */
    @Column(name = "action", length = 128, nullable = false)
    private String action;

    /** 动作参数（JSON 文本，恢复执行时解析回 Map 注入工具） */
    @Column(name = "params", columnDefinition = "MEDIUMTEXT NOT NULL")
    private String params;

    /** 操作目标（人类可读，如 doc#1） */
    @Column(name = "target", length = 255)
    private String target;

    /** 申请理由（模型/用户发起高危操作的说明） */
    @Column(name = "reason", length = 1024)
    private String reason;

    /** 审批状态：PENDING/APPROVED/REJECTED */
    @Column(name = "status", length = 32, nullable = false)
    private String status = "PENDING";

    // ===== P2 项4：审批通过后的异步执行状态机（与 status 正交）=====
    // status 描述「审批决议」（PENDING→APPROVED/REJECTED）；
    // executionState 描述「审批通过后高危工具的异步执行进度」：
    //   QUEUED（已受理，排队待执行）→ RUNNING（执行中）→ SUCCEEDED / FAILED（终态）。
    // 演示代码（Demo）：approve 同步执行高危工具，无此状态；
    // 生产推荐写法（Prod）：approve 仅置位 + 线程池异步执行，前端轮询 GET /api/approvals/{id} 看 executionState。
    /** 异步执行状态：QUEUED/RUNNING/SUCCEEDED/FAILED（历史行可为空，视为未进入异步执行） */
    @Column(name = "execution_state", length = 32)
    private String executionState;

    /** 异步执行成功后的最终答案（执行完回写，供轮询接口读取） */
    @Column(name = "final_answer", columnDefinition = "MEDIUMTEXT")
    private String finalAnswer;

    /** 异步执行失败原因（executionState=FAILED 时回填；上下文丢失等业务错误也在此） */
    @Column(name = "error_message", length = 1024)
    private String errorMessage;

    /** P2 项7：失败时的业务错误码（如 APPROVAL_CONTEXT_LOST；成功/排队为空） */
    @Column(name = "error_code", length = 64)
    private String errorCode;

    /** 申请人（发起高危操作的用户） */
    @Column(name = "requester_id", length = 64, nullable = false)
    private String requesterId;

    /** 审批人（approve/reject 时回填） */
    @Column(name = "approver_id", length = 64)
    private String approverId;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    /** 处理时间（审批完成时回填） */
    @Column(name = "resolved_at")
    private LocalDateTime resolvedAt;

    /**
     * P1 项3：JPA 乐观锁版本号（@Version）。
     * ------------------------------------------------------------------------
     * 演示代码（Demo）：与 Repository 的条件更新 casResolvePENDING 组合使用 ——
     *   写入前以 WHERE status='PENDING' 做原子 CAS，affectedRows=0 即并发冲突；
     *   @Version 同时给任何后续 repo.save(e) 兜底（合并时带版本校验，防丢失更新）。
     * 生产推荐写法（Prod）：乐观锁 + 数据库唯一约束/分布式锁双保险，冲突请求直接 409。
     */
    @Version
    @Column(name = "version")
    private Long version;
}
