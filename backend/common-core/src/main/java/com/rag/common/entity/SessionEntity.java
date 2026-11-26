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
 * 会话实体（契约 §6：sessions）
 */
@Data
@Entity
@Table(name = "sessions")
public class SessionEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 会话 ID */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "session_id")
    private Long sessionId;

    /** 所属用户 */
    @Column(name = "user_id", length = 64)
    private String userId;

    /** 会话标题（缺省取首条问题截断） */
    @Column(name = "title", length = 512)
    private String title;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
