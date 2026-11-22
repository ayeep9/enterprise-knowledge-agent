-- =============================================================================
-- V9：P18 知识库文档回收站 + 版本快照 + 双索引清理状态
-- -----------------------------------------------------------------------------
-- 变更：
--   1) documents 追加 kb_id / clean_state / clean_error / current_version
--      （历史 P3 文档 kb_id 为空，首次回收站操作时回填为 kb-{owner}）；
--   2) 新增 kb_doc_snapshot：只存源文件副本的 MinIO 路径与版本元信息，
--      不复制向量；回滚时物化为新源对象并复用 P17 导入流水线增量向量化。
-- 说明：
--   - 不修改 kb_import_task（P17）表结构；
--   - 清理状态 CLEAN / CLEAN_FAILED 用于「Milvus+BM25 成对清理」失败重试；
--   - 索引 idx_documents_kb 支撑「按知识库空间查回收站」。
-- =============================================================================
ALTER TABLE documents
    ADD COLUMN kb_id           VARCHAR(64) NULL COMMENT '知识库空间 ID（P18，历史文档为空）',
    ADD COLUMN clean_state     VARCHAR(16) NOT NULL DEFAULT 'CLEAN' COMMENT '双索引清理状态：CLEAN/CLEAN_FAILED',
    ADD COLUMN clean_error     VARCHAR(500) NULL COMMENT '双索引清理失败原因（截断）',
    ADD COLUMN current_version INT NOT NULL DEFAULT 1 COMMENT '当前版本号（P18 快照版本）',
    ADD INDEX idx_documents_kb (kb_id, deleted_at);

CREATE TABLE IF NOT EXISTS kb_doc_snapshot (
    snapshot_id  BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    doc_id       BIGINT        NOT NULL COMMENT '文档 ID',
    kb_id        VARCHAR(64)   DEFAULT NULL COMMENT '知识库空间 ID',
    version      INT           NOT NULL COMMENT '版本号（自 1 递增）',
    object_name  VARCHAR(1024) NOT NULL COMMENT '快照对象名（MinIO 独立路径，不覆盖源文件）',
    filename     VARCHAR(512)  DEFAULT NULL COMMENT '原始文件名',
    file_size    BIGINT        DEFAULT NULL COMMENT '文件大小（字节）',
    content_type VARCHAR(128)  DEFAULT NULL COMMENT '内容类型',
    reason       VARCHAR(32)   DEFAULT NULL COMMENT '生成原因：OVERWRITE/ROLLBACK',
    created_by   VARCHAR(64)   DEFAULT NULL COMMENT '操作人',
    created_at   DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    PRIMARY KEY (snapshot_id),
    KEY idx_kb_snapshot_doc (doc_id, version),
    KEY idx_kb_snapshot_kb (kb_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='文档版本快照（P18）';
