package com.rag.agent.toolkit.session;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 会话实体 SessionEntity（P13，表 agent_session）
 * ----------------------------------------------------------------------------
 * 一行 = 一个用户会话：归属 user_id、状态（ACTIVE/ARCHIVED/EXPIRED/DELETED）、
 * 消息计数与字符计数（压缩判定输入）、最后活跃与过期时间（TTL 滑动过期）、
 * 压缩次数/最后压缩时间。软删除用 deleted + status=DELETED 双标记。
 *
 * 主键自增 BIGINT：与 P12 审计表 agent_tool_audit.session_id BIGINT 对齐，
 * 会话内工具调用可自动按 session_id 关联审计（门禁⑤）。
 * 索引：user_id、expire_at、status 由 Flyway V7 建。
 * 实体名显式声明 AgentSessionEntity：common-core 已有
 * com.rag.common.entity.SessionEntity（/api/sessions 的聊天会话），两者默认
 * 实体名都是 SessionEntity，会导致 Hibernate「share the entity name」启动失败
 * （P13 实测踩到）。
 * ============================================================================
 */
@Data
@Entity(name = "AgentSessionEntity")
@Table(name = "agent_session", indexes = {
        @Index(name = "idx_session_user", columnList = "user_id"),
        @Index(name = "idx_session_expire", columnList = "expire_at"),
        @Index(name = "idx_session_status", columnList = "status")
})
public class SessionEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 会话 ID（自增主键，同时作为 LangChain4j memoryId 的字符串形式）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 归属用户。 */
    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    /** 会话标题（可空，默认取首条用户消息前 50 字）。 */
    @Column(name = "title", length = 200)
    private String title;

    /** 会话状态。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private SessionStatus status = SessionStatus.ACTIVE;

    /** 消息总行数（含摘要行）。 */
    @Column(name = "message_count", nullable = false)
    private int messageCount;

    /** 未压缩消息字符总数（压缩判定输入）。 */
    @Column(name = "char_count", nullable = false)
    private int charCount;

    /** 已压缩消息行数。 */
    @Column(name = "compressed_count", nullable = false)
    private int compressedCount;

    /** 压缩成功次数。 */
    @Column(name = "compress_count", nullable = false)
    private int compressCount;

    /** 最后一次压缩成功时间。 */
    @Column(name = "compressed_at")
    private LocalDateTime compressedAt;

    /** 创建时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** 最后活跃时间。 */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /** 过期时间（null = 永不过期）。 */
    @Column(name = "expire_at")
    private LocalDateTime expireAt;

    /** 软删除标记。 */
    @Column(name = "deleted", nullable = false)
    private boolean deleted;

    /** 删除时间。 */
    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;
}
