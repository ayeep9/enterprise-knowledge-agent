package com.rag.common.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import lombok.Data;

/**
 * 租户主表（P30）：平台级全局表，不参与 @TenantId 过滤。
 */
@Data
@Entity
@Table(name = "rag_tenant")
public class RagTenantEntity {

    /** 自增主键。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 租户业务 ID（唯一）。 */
    @Column(name = "tenant_id", nullable = false, unique = true, length = 64)
    private String tenantId;

    /** 租户名称。 */
    @Column(name = "name", nullable = false, length = 128)
    private String name;

    /** 状态：ACTIVE/DISABLED。 */
    @Column(name = "status", nullable = false, length = 16)
    private String status = "ACTIVE";

    /** 文档总量配额。 */
    @Column(name = "doc_limit")
    private Long docLimit;

    /** 分片总量配额。 */
    @Column(name = "chunk_limit")
    private Long chunkLimit;

    /** 会话总量配额。 */
    @Column(name = "session_limit")
    private Long sessionLimit;

    /** 每日导出次数配额。 */
    @Column(name = "export_daily_limit")
    private Long exportDailyLimit;

    /** 每日模型调用配额。 */
    @Column(name = "model_daily_limit")
    private Long modelDailyLimit;

    /** 是否灰度启用 P30 新增管控。 */
    @Column(name = "grayscale_enabled")
    private Boolean grayscaleEnabled = Boolean.TRUE;

    /** 创建时间。 */
    @Column(name = "create_time")
    private LocalDateTime createTime;

    /** 更新时间。 */
    @Column(name = "update_time")
    private LocalDateTime updateTime;
}