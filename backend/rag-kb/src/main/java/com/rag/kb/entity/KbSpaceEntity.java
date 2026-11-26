package com.rag.kb.entity;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 知识库空间实体 KbSpaceEntity（P17，表 kb_space）
 * ----------------------------------------------------------------------------
 * 空间隔离的最小载体：kbId → ownerId。个人默认空间为 kb-{userId}（首次上传自动创建）；
 * 上传/查询/重推死信前由权限切面校验 owner 或 ADMIN（门禁④）。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "kb_space")
public class KbSpaceEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 知识库 ID（业务主键，如 kb-alice）。 */
    @Id
    @Column(name = "kb_id", length = 64)
    private String kbId;

    /** 空间名称。 */
    @Column(name = "name", length = 128)
    private String name;

    /** 空间所有者（创建者）。 */
    @Column(name = "owner_id", nullable = false, length = 64)
    private String ownerId;

    /** 创建时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    // ==========================================================================
    // P19：空间生命周期 / 灰度停用 / 软删除
    // ==========================================================================

    /** 空间状态：ACTIVE=正常，DISABLED=停用（读写拦截），DELETED=软删除。 */
    @Column(name = "status", length = 16)
    private String status;

    /** 空间描述。 */
    @Column(name = "description", length = 512)
    private String description;

    /** 更新时间。 */
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** 软删除时间（status=DELETED 时非空）。 */
    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;

    /** 软删除操作人。 */
    @Column(name = "deleted_by", length = 64)
    private String deletedBy;

    /**
     * 生效状态（历史行 status 为空按 ACTIVE）。
     *
     * @return ACTIVE/DISABLED/DELETED
     */
    public String effectiveStatus() {
        return status == null || status.isBlank() ? "ACTIVE" : status;
    }

    /**
     * 是否可用（未被停用/删除）。
     *
     * @return true=可用
     */
    public boolean active() {
        return "ACTIVE".equals(effectiveStatus());
    }
}
