package com.rag.kb.entity;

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
}
