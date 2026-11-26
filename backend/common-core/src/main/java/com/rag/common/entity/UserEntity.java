package com.rag.common.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;
import org.hibernate.annotations.TenantId;

/**
 * ============================================================================
 * 用户实体（契约 §6：users(user_id PK, display_name, role)）
 * ----------------------------------------------------------------------------
 * 种子用户：alice（管理员）/ bob（普通成员），由 DataSeeder 启动幂等写入。
 * user_id 直接取登录名（X-User-Id 头），演示阶段不做密码体系。
 */
@Data
@Entity
@Table(name = "users")
public class UserEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 用户 ID（登录名，alice/bob） */
    @Id
    @Column(name = "user_id", length = 64)
    private String userId;

    /** 展示名 */
    @Column(name = "display_name", length = 128)
    private String displayName;

    /** 角色：ADMIN / MEMBER */
    @Column(name = "role", length = 32)
    private String role;

    /**
     * R2 阶段B-B1：BCrypt 密码哈希（V4 迁移新增列，VARCHAR(60) 存 $2a$10$... 输出）。
     * NULL 表示该用户尚未设置密码——登录将返回 PASSWORD_NOT_SET(1006)。
     * 注意：永远不存明文；这里只持有哈希串，校验走 BCryptPasswordEncoder.matches。
     */
    @Column(name = "password_hash", length = 60)
    private String passwordHash;

    /** P30 平台角色：PLATFORM_ADMIN / TENANT_ADMIN / MEMBER（与旧 role 并存，旧 role 继续管空间）。 */
    @Column(name = "tenant_role", length = 32)
    private String tenantRole = "MEMBER";
}
