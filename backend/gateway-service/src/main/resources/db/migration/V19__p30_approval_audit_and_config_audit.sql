-- =============================================================================
-- V19：P30 审批业务闭环与链路审计
--   1) approvals 增加 session_id：审批记录可按会话串联（历史行保持 NULL）；
--   2) 新建 approval_audit：审批单每次状态变更的审计流水（关联 sessionId/traceId）；
--   3) 新建 nacos_config_audit：Nacos 配置变更审计（rag-gateway.yaml 监听落库）。
-- 说明：本脚本只做加法，不修改/删除已有列，可安全回滚（DROP 新表 + DROP 新列）。
-- =============================================================================

ALTER TABLE approvals
    ADD COLUMN session_id BIGINT NULL COMMENT '关联会话 ID（P30）' AFTER task_id;

-- approvals.version：@Version 乐观锁列。部分历史库由手工补列/旧 DDL 引入，
-- 新库 V1–V18 并未创建；这里按需补齐，已存在则跳过（MySQL 无 ADD COLUMN IF NOT EXISTS）。
SET @has_version := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'approvals' AND COLUMN_NAME = 'version'
);
SET @ddl := IF(@has_version = 0,
    'ALTER TABLE approvals ADD COLUMN version BIGINT NOT NULL DEFAULT 0 COMMENT ''乐观锁版本（P30 补齐）'' AFTER resolved_at',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS approval_audit (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id    VARCHAR(64)  NOT NULL DEFAULT 'tenant-default' COMMENT '租户',
    approval_id  BIGINT       NOT NULL COMMENT '审批单 ID',
    session_id   BIGINT       NULL COMMENT '关联会话 ID',
    trace_id     VARCHAR(128) NULL COMMENT '关联链路 traceId',
    action       VARCHAR(32)  NOT NULL COMMENT 'CREATE/UPDATE/CANCEL/APPROVE/REJECT/CALLBACK',
    operator     VARCHAR(64)  NOT NULL COMMENT '操作人',
    from_status  VARCHAR(32)  NULL COMMENT '变更前状态',
    to_status    VARCHAR(32)  NULL COMMENT '变更后状态',
    note         VARCHAR(1024) NULL COMMENT '备注',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间',
    KEY idx_approval_audit_approval (approval_id),
    KEY idx_approval_audit_tenant_time (tenant_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '审批单审计流水（P30）';

CREATE TABLE IF NOT EXISTS nacos_config_audit (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    data_id      VARCHAR(255) NOT NULL COMMENT '配置 dataId',
    group_id     VARCHAR(128) NOT NULL DEFAULT 'DEFAULT_GROUP' COMMENT '配置分组',
    tenant_scope VARCHAR(128) NOT NULL DEFAULT 'GLOBAL' COMMENT '生效范围（网关配置为 GLOBAL）',
    operator     VARCHAR(64)  NOT NULL COMMENT '变更来源/操作人（Nacos 推送无用户信息时记录来源）',
    changed_keys TEXT         NULL COMMENT '本次变更的 key 列表（逗号分隔）',
    old_value    MEDIUMTEXT   NULL COMMENT '变更前内容（截断至 64KB）',
    new_value    MEDIUMTEXT   NULL COMMENT '变更后内容（截断至 64KB）',
    change_note  VARCHAR(512) NULL COMMENT '变更说明',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '变更时间',
    KEY idx_nacos_config_audit_time (created_at),
    KEY idx_nacos_config_audit_data (data_id, group_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'Nacos 配置变更审计（P30）';
