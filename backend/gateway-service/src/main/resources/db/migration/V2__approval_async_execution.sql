-- =============================================================================
-- V2__approval_async_execution.sql —— P2 项4/项7：审批异步执行状态字段
-- -----------------------------------------------------------------------------
-- 背景：approve 由「同步执行高危工具」改为「仅置位 + 线程池异步执行」，
-- 需要在 approvals 表记录执行进度与结果，供前端轮询 GET /api/approvals/{id}。
--
-- 兼容性：
--   - 全新库：V1 先建 approvals（无以下列），本迁移再补上三列 + 错误码列；
--   - 既有库：V1 的 CREATE TABLE IF NOT EXISTS 为 no-op，本迁移直接给老表加列，
--     不影响既有数据（新列可空）。
-- 注意：MySQL 不支持 ADD COLUMN IF NOT EXISTS；Flyway 保证每个版本只执行一次，
--   故此处无需幂等包裹。
-- =============================================================================

ALTER TABLE approvals
  ADD COLUMN execution_state VARCHAR(32)  DEFAULT NULL COMMENT 'P2项4 异步执行状态: QUEUED/RUNNING/SUCCEEDED/FAILED',
  ADD COLUMN final_answer    MEDIUMTEXT   DEFAULT NULL COMMENT 'P2项4 执行成功后的最终答案',
  ADD COLUMN error_message   VARCHAR(1024) DEFAULT NULL COMMENT 'P2项4/7 执行失败原因',
  ADD COLUMN error_code      VARCHAR(64)  DEFAULT NULL COMMENT 'P2项7 失败业务错误码(如 APPROVAL_CONTEXT_LOST)';
