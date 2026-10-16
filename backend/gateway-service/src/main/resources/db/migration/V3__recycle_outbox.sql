-- =============================================================================
-- V3__recycle_outbox.sql —— P3 项9：删除一致性（软删除回收站 + 事务性发件箱）
-- -----------------------------------------------------------------------------
-- 背景：高危删除此前为「MySQL/MinIO/Milvus/BM25/权限行」级联硬删，任一外部资源
--       失败即半删除、不可恢复。本迁移引入：
--   1) documents 软删字段：删除改为置 deleted_at（检索不可见，原文件保留可恢复）；
--   2) recycle_outbox 发件箱表：记录每次 SOFT_DELETE/PURGE/RESTORE 的状态机
--      （PENDING → SUCCEEDED/FAILED），FAILED 记录供补偿扫描（生产建议定时重扫
--      或事件驱动补偿；演示为简化实现：仅告警 + bad case）。
--
-- 兼容性：
--   - 全新库：V1 建 documents（无软删列）→ 本迁移补三列；
--   - 既有库：列新增可空，存量文档 deleted_at=NULL 即「未删除」，行为不变。
-- 注意：MySQL 不支持 ADD COLUMN IF NOT EXISTS；Flyway 保证每版本只执行一次。
-- =============================================================================

-- -----------------------------------------------------------------------------
-- documents 表：软删除三列（NULL = 未删除，主列表/检索均过滤 deleted_at IS NULL）
-- -----------------------------------------------------------------------------
ALTER TABLE documents
  ADD COLUMN deleted_at     DATETIME      DEFAULT NULL COMMENT 'P3项9 软删除时间(NULL=未删除;非空=在回收站)',
  ADD COLUMN deleted_by     VARCHAR(64)   DEFAULT NULL COMMENT 'P3项9 软删除操作人 user_id',
  ADD COLUMN deleted_reason VARCHAR(255)  DEFAULT NULL COMMENT 'P3项9 软删除原因(可选备注)';

-- -----------------------------------------------------------------------------
-- recycle_outbox 表：删除一致性事务性发件箱（删除/恢复/彻底删除的状态机留痕）
--   operation：SOFT_DELETE(移入回收站) / RESTORE(从回收站恢复) / PURGE(彻底删除)
--   state    ：PENDING(已受理) → SUCCEEDED(外部资源清理完成) / FAILED(需补偿)
--   attempts ：补偿重试次数（演示未自动重试，仅记录；生产建议定时重扫 FAILED 重试）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS recycle_outbox (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '发件箱记录ID',
  doc_id      BIGINT UNSIGNED NOT NULL COMMENT '关联文档ID(documents.doc_id)',
  operation   VARCHAR(32)     NOT NULL COMMENT '操作类型: SOFT_DELETE/RESTORE/PURGE',
  state       VARCHAR(32)     NOT NULL DEFAULT 'PENDING' COMMENT '状态: PENDING/SUCCEEDED/FAILED',
  error_msg   VARCHAR(1024)   DEFAULT NULL COMMENT 'FAILED 时的错误摘要(补偿排查用)',
  attempts    INT             NOT NULL DEFAULT 0 COMMENT '已补偿重试次数',
  created_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近状态变更时间',
  PRIMARY KEY (id),
  KEY idx_outbox_doc (doc_id),
  KEY idx_outbox_state (state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='P3项9 删除一致性发件箱表';
