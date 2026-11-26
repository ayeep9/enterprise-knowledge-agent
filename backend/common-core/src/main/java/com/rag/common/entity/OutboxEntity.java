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
 * 删除一致性发件箱实体 OutboxEntity（P3 项9：recycle_outbox 表）
 * ----------------------------------------------------------------------------
 * 状态机：PENDING（事务内已落库，外部资源清理开始）→ SUCCEEDED（Milvus/BM25/MinIO
 *   等外部资源已处理完）/ FAILED（任一外部资源失败，error_msg 留痕，待补偿）。
 *
 * operation 取值：
 *   SOFT_DELETE —— 高危审批删除：置 documents.deleted_at + 清理 Milvus/BM25（MinIO 保留）；
 *   RESTORE     —— 回收站恢复：deleted_at=NULL + 重新 embedding/重插 Milvus/重建 BM25；
 *   PURGE       —— 彻底删除：删 MinIO 对象 + 删 MySQL 行（含权限行），不可恢复。
 *
 * 演示代码（Demo）：FAILED 仅记 bad case + 告警日志，不自动重试；
 * 生产推荐写法（Prod）：定时任务每日重扫 state=FAILED 的记录按 attempts 退避重试，
 *   或接 MQ 事件驱动补偿；重试超过上限转人工工单。
 */
@Data
@Entity
@Table(name = "recycle_outbox")
public class OutboxEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 操作类型：软删除（移入回收站） */
    public static final String OP_SOFT_DELETE = "SOFT_DELETE";
    /** 操作类型：从回收站恢复 */
    public static final String OP_RESTORE = "RESTORE";
    /** 操作类型：彻底删除（不可恢复） */
    public static final String OP_PURGE = "PURGE";

    /** 状态：已受理，外部资源清理进行中 */
    public static final String STATE_PENDING = "PENDING";
    /** 状态：全部完成 */
    public static final String STATE_SUCCEEDED = "SUCCEEDED";
    /** 状态：失败，待补偿（A2：OutboxCompensationScheduler 重扫此状态） */
    public static final String STATE_FAILED = "FAILED";
    /**
     * A2：状态：自动补偿达上限，转人工（NEEDS_MANUAL）。
     * 由补偿调度器在 attempts>=max 时写入；此后不再被 findByState(FAILED) 扫到，
     * 即「不再自动重试」，等待人工介入（bad_cases 表 + [ALERT][NEEDS_MANUAL] 告警日志）。
     */
    public static final String STATE_NEEDS_MANUAL = "NEEDS_MANUAL";

    /** 发件箱记录 ID（自增主键） */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 关联文档 ID */
    @Column(name = "doc_id")
    private Long docId;

    /** 操作类型：SOFT_DELETE/RESTORE/PURGE */
    @Column(name = "operation", length = 32)
    private String operation;

    /** 状态：PENDING/SUCCEEDED/FAILED */
    @Column(name = "state", length = 32)
    private String state;

    /** FAILED 时的错误摘要 */
    @Column(name = "error_msg", length = 1024)
    private String errorMsg;

    /** 已补偿重试次数 */
    @Column(name = "attempts")
    private Integer attempts = 0;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    /** 最近状态变更时间 */
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
