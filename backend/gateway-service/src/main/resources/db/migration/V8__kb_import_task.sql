-- =============================================================================
-- V8：P17 知识库文档异步导入流水线表 kb_space / kb_import_task
-- -----------------------------------------------------------------------------
-- 用途：
--   kb_space        知识库空间归属（owner/admin 校验，禁止跨库导入）
--   kb_import_task  导入任务状态机（PENDING/UPLOADED/PARSING/CHUNKING/EMBEDDING/
--                   SUCCESS/FAILED/DEAD）、重试计数、分片统计、traceId 检索
-- 索引：owner_id（我的任务）、status（并发配额/死信筛选）、trace_id（链路排查）、
--       kb_id（按库检索）。
-- 幂等：CREATE TABLE IF NOT EXISTS；存量库由 Flyway 启动自动补表。
-- 说明：源文件在 MinIO，向量在 Milvus，BM25 在本地快照；本表只存任务元数据。
-- =============================================================================
CREATE TABLE IF NOT EXISTS kb_space (
    kb_id      VARCHAR(64) NOT NULL COMMENT '知识库空间 ID（个人默认空间为 kb-{userId}）',
    name       VARCHAR(200) DEFAULT NULL COMMENT '空间名称',
    owner_id   VARCHAR(64) NOT NULL COMMENT '空间所有者',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    PRIMARY KEY (kb_id),
    KEY idx_kb_space_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='知识库空间（P17）';

CREATE TABLE IF NOT EXISTS kb_import_task (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    kb_id        VARCHAR(64)  NOT NULL COMMENT '知识库空间 ID',
    owner_id     VARCHAR(64)  NOT NULL COMMENT '上传者',
    filename     VARCHAR(512) DEFAULT NULL COMMENT '原始文件名',
    title        VARCHAR(512) DEFAULT NULL COMMENT '标题（缺省=文件名）',
    object_name  VARCHAR(1024) DEFAULT NULL COMMENT 'MinIO 对象名（源文件）',
    content_type VARCHAR(128) DEFAULT NULL COMMENT '内容类型',
    file_size    BIGINT       DEFAULT NULL COMMENT '文件大小（字节）',
    trace_id     VARCHAR(64)  DEFAULT NULL COMMENT '全链路追踪 ID',
    status       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/UPLOADED/PARSING/CHUNKING/EMBEDDING/SUCCESS/FAILED/DEAD',
    error_type   VARCHAR(64)  DEFAULT NULL COMMENT '异常分类（PARSE_FAILED/FILE_TYPE_NOT_ALLOWED/MILVUS_UNAVAILABLE…）',
    error_msg    VARCHAR(1000) DEFAULT NULL COMMENT '失败原因（截断）',
    retry_count  INT          NOT NULL DEFAULT 0 COMMENT '已重试次数',
    doc_id       BIGINT       DEFAULT NULL COMMENT '成功后的文档 ID（重试复用同一行）',
    chunk_total  INT          NOT NULL DEFAULT 0 COMMENT '分片总数',
    chunk_done   INT          NOT NULL DEFAULT 0 COMMENT '成功入库分片数',
    created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    finished_at  DATETIME(3)  DEFAULT NULL COMMENT '终态时间（SUCCESS/FAILED/DEAD）',
    PRIMARY KEY (id),
    KEY idx_kb_task_owner (owner_id, id),
    KEY idx_kb_task_status (status, id),
    KEY idx_kb_task_trace (trace_id),
    KEY idx_kb_task_kb (kb_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='知识库导入任务（P17）';
