package com.rag.common.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;

/**
 * ============================================================================
 * 文档权限实体（契约 §6：doc_permission，UNIQUE(doc_id,user_id)）
 * ----------------------------------------------------------------------------
 * 上传时对 owner 隐式授权；演示权限过滤：bob 无任何文档权限。
 * 检索时据此生成 Milvus 下推过滤表达式。
 */
@Data
@Entity
@Table(name = "doc_permission",
        uniqueConstraints = @UniqueConstraint(columnNames = {"doc_id", "user_id"}))
public class DocPermissionEntity {

    /** 主键 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 文档 ID */
    @Column(name = "doc_id")
    private Long docId;

    /** 被授权用户 ID */
    @Column(name = "user_id", length = 64)
    private String userId;
}
