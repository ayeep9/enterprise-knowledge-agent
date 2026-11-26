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
 * 聊天消息实体（契约 §6：chat_messages）
 * ----------------------------------------------------------------------------
 * role：user / assistant；token_count 记录该消息 token 估算值。
 * 注意：content 必须显式 columnDefinition=MEDIUMTEXT——
 *   若仅用 @Lob 而不声明 columnDefinition，Hibernate + MySQL 默认漂移为 TINYTEXT(255)，
 *   长 RAG 回答落库会报 Data too long（与 init.sql 的 MEDIUMTEXT 对齐）。
 */
@Data
@Entity
@Table(name = "chat_messages")
public class ChatMessageEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 消息 ID */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "message_id")
    private Long messageId;

    /** 所属会话 */
    @Column(name = "session_id")
    private Long sessionId;

    /** 角色：user / assistant */
    @Column(name = "role", length = 16)
    private String role;

    /** 消息正文（MEDIUMTEXT，与 init.sql 对齐；长 RAG 回答可达数 KB） */
    @Column(name = "content", columnDefinition = "MEDIUMTEXT NOT NULL")
    private String content;

    /** token 数（演示估算值） */
    @Column(name = "token_count")
    private Integer tokenCount = 0;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
