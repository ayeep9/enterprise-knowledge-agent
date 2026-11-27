-- =============================================================================
-- V16__hardcase_mining.sql（P29 难例挖掘与检索数据闭环）
-- 职责：
--   1. rag_retrieval_sample 追加挖掘标签/等级/导出批次列 + 索引（复用现有样本，不新增采集）；
--   2. 新增 rag_reindex_task 增量重索引任务表（幂等指纹/冷却/撤销/进度）。
-- 回滚：DROP TABLE rag_reindex_task；ALTER TABLE rag_retrieval_sample DROP 三列。
--
-- P29/D2：列/索引为幂等 DDL（先查 information_schema 再 ALTER），
-- 兼容 init.sql 旧版本已预建列的全新实例与已执行过迁移的存量实例。
-- =============================================================================

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'mining_label') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN mining_label VARCHAR(128) NULL COMMENT ''P29 难例标签（逗号分隔，可多标签）''',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'mining_level') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN mining_level VARCHAR(16) NULL COMMENT ''P29 难例等级 CRITICAL/HIGH/MEDIUM''',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'export_batch_id') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN export_batch_id VARCHAR(64) NULL COMMENT ''P29 导出批次 ID''',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND INDEX_NAME = 'idx_sample_mining') = 0,
    'ALTER TABLE rag_retrieval_sample ADD KEY idx_sample_mining (mining_label)',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND INDEX_NAME = 'idx_sample_export') = 0,
    'ALTER TABLE rag_retrieval_sample ADD KEY idx_sample_export (export_batch_id)',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS rag_reindex_task (
    task_id            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '任务主键',
    kb_id              VARCHAR(64)   NOT NULL COMMENT '知识库空间 ID',
    reason             VARCHAR(32)   NOT NULL COMMENT 'AUTO_BAD_RATE/MANUAL',
    window_fingerprint VARCHAR(128)  NULL COMMENT '幂等指纹 kbId+窗口桶',
    sample_snapshot    LONGTEXT      NULL COMMENT '触发时样本快照(窗口/难例数/坏样本率)',
    status             VARCHAR(16)   NOT NULL COMMENT 'PENDING/RUNNING/SUCCESS/FAILED/CANCELLED',
    doc_total          INT           NOT NULL DEFAULT 0 COMMENT '待重建文档数',
    doc_done           INT           NOT NULL DEFAULT 0 COMMENT '已完成文档数',
    detail             VARCHAR(1000) NULL COMMENT '执行详情',
    operator           VARCHAR(64)   NULL COMMENT '触发人/auto',
    cooldown_until     DATETIME(6)   NULL COMMENT '冷却截止时间',
    create_time        DATETIME(6)   NOT NULL COMMENT '创建时间',
    update_time        DATETIME(6)   NOT NULL COMMENT '更新时间',
    PRIMARY KEY (task_id),
    KEY idx_reindex_kb_status (kb_id, status),
    KEY idx_reindex_fingerprint (kb_id, window_fingerprint)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P29 增量重索引任务';
