-- ============================================================================
-- P24 检索负反馈闭环：样本表扩展（复用 P23 rag_retrieval_sample，不新增业务表）
-- ----------------------------------------------------------------------------
-- 新增列：
--   source            样本来源 AUTO_SAMPLE（P23 自动采样）/ USER_FEEDBACK（P24 回流）
--   feedback_type     反馈类型 IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR
--   session_id        反馈所属会话（字符串，兼容内存会话）
--   message_id        反馈所属消息
--   feedback_operator 反馈提交人（列名避开 MySQL 关键字 operator）
-- 存量数据统一回填 AUTO_SAMPLE，保证 P23 报表/导出行为不变。
-- 回滚：DROP COLUMN 五列 + 两个索引（见 ADR-17 §8）。
--
-- P29/D2：改为幂等 DDL——先查 information_schema，缺列/缺索引才执行 ALTER。
-- 兼容两类实例：
--   1) 全新实例：init.sql 已不再预建这些列，本脚本负责补齐；
--   2) 已有实例：init.sql 旧版本已建过列/索引，本脚本跳过，不再 Duplicate column。
-- ============================================================================

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'source') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN source VARCHAR(24) NULL COMMENT ''样本来源 AUTO_SAMPLE/USER_FEEDBACK'' AFTER created_at',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'feedback_type') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN feedback_type VARCHAR(24) NULL COMMENT ''反馈类型 IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR'' AFTER source',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'session_id') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN session_id VARCHAR(64) NULL COMMENT ''反馈所属会话'' AFTER feedback_type',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'message_id') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN message_id VARCHAR(128) NULL COMMENT ''反馈所属消息'' AFTER session_id',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND COLUMN_NAME = 'feedback_operator') = 0,
    'ALTER TABLE rag_retrieval_sample ADD COLUMN feedback_operator VARCHAR(64) NULL COMMENT ''反馈提交人'' AFTER message_id',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND INDEX_NAME = 'idx_sample_source') = 0,
    'ALTER TABLE rag_retrieval_sample ADD KEY idx_sample_source (source, created_at)',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF((SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_retrieval_sample'
                  AND INDEX_NAME = 'idx_sample_session') = 0,
    'ALTER TABLE rag_retrieval_sample ADD KEY idx_sample_session (session_id)',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

UPDATE rag_retrieval_sample SET source = 'AUTO_SAMPLE' WHERE source IS NULL;
