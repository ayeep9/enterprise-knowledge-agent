package com.rag.kb.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 知识库空间成员实体 KbSpaceMemberEntity（P19，表 kb_space_member）
 * ----------------------------------------------------------------------------
 * 一行 = 某用户在某空间的角色。唯一键 (kb_id, user_id)。
 * 存量空间的 owner 由 V10 迁移脚本自动补为 OWNER；运行期 KbRbacService 仍会
 * 懒迁移缺失的 owner 成员行（防止手工建空间漏登记）。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "kb_space_member")
public class KbSpaceMemberEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 知识库空间 ID。 */
    @Column(name = "kb_id", nullable = false, length = 64)
    private String kbId;

    /** 成员用户 ID。 */
    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    /** 角色：OWNER/ADMIN/EDITOR/READER。 */
    @Column(name = "role", nullable = false, length = 16)
    private String role;

    /** 授权人。 */
    @Column(name = "granted_by", length = 64)
    private String grantedBy;

    /** 创建时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** 更新时间。 */
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
