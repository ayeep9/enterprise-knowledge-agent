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
-- ============================================================================

ALTER TABLE rag_retrieval_sample
    ADD COLUMN source            VARCHAR(24)  NULL COMMENT '样本来源 AUTO_SAMPLE/USER_FEEDBACK' AFTER created_at,
    ADD COLUMN feedback_type     VARCHAR(24)  NULL COMMENT '反馈类型 IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR' AFTER source,
    ADD COLUMN session_id        VARCHAR(64)  NULL COMMENT '反馈所属会话' AFTER feedback_type,
    ADD COLUMN message_id        VARCHAR(128) NULL COMMENT '反馈所属消息' AFTER session_id,
    ADD COLUMN feedback_operator VARCHAR(64)  NULL COMMENT '反馈提交人' AFTER message_id,
    ADD KEY idx_sample_source (source, created_at),
    ADD KEY idx_sample_session (session_id);

UPDATE rag_retrieval_sample SET source = 'AUTO_SAMPLE' WHERE source IS NULL;
