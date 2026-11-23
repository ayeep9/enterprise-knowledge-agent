-- ============================================================================
-- P23 检索质量评估：样本 / 任务 / 标注工单 / 打分明细
-- ----------------------------------------------------------------------------
-- 四张独立表（与业务表无外键，避免评估数据影响主链路；按 kb_id/task_id 逻辑关联）：
--   rag_retrieval_sample   检索样本（异步采样落库，可离线复现检索条件）
--   rag_evaluation_task    评估任务（平台 ADMIN 创建，绑定空间已采样样本）
--   rag_annotation_ticket  标注工单（样本 × 标注人，幂等唯一）
--   rag_annotation_score   打分（三维 1-5 分 + 备注 + 坏样本标记，样本 × 标注人唯一）
-- 清理：TRUNCATE 四表即可（软回滚见 ADR-16 §11）；不影响 documents/kb_import_task 等业务表。
-- ============================================================================

CREATE TABLE IF NOT EXISTS rag_retrieval_sample (
    sample_id       BIGINT       NOT NULL AUTO_INCREMENT COMMENT '样本主键',
    task_id         BIGINT       NULL COMMENT '所属评估任务（NULL=未绑定）',
    kb_id           VARCHAR(64)  NULL COMMENT '知识库空间 ID',
    exp_id          VARCHAR(64)  NULL COMMENT 'A/B 实验 ID（baseline=基线）',
    version         VARCHAR(64)  NULL COMMENT '实验版本（baseline=基线）',
    query_text      VARCHAR(1000) NOT NULL COMMENT '用户问句（截断 1000）',
    strategy_sig    VARCHAR(64)  NULL COMMENT 'P21 融合策略签名',
    experiment_sig  VARCHAR(64)  NULL COMMENT 'P22 实验签名',
    cache_status    VARCHAR(16)  NULL COMMENT '缓存状态 HIT_L1/HIT_L2/MISS/BYPASS',
    trace_id        VARCHAR(64)  NULL COMMENT '链路 traceId',
    latency_ms      INT          NULL COMMENT '检索耗时(ms)',
    hit_count       INT          NULL COMMENT '命中片数',
    recall_json     LONGTEXT     NULL COMMENT '原始召回 JSON（vector[]/bm25[]）',
    fused_json      LONGTEXT     NULL COMMENT '融合结果 JSON（topN 元信息+正文截断）',
    created_at      DATETIME(6)  NOT NULL COMMENT '采样时间',
    PRIMARY KEY (sample_id),
    KEY idx_sample_kb_time (kb_id, created_at),
    KEY idx_sample_task (task_id),
    KEY idx_sample_exp (exp_id, version)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P23 检索样本';

CREATE TABLE IF NOT EXISTS rag_evaluation_task (
    task_id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '任务主键',
    task_name       VARCHAR(128) NOT NULL COMMENT '任务名',
    kb_id           VARCHAR(64)  NOT NULL COMMENT '知识库空间 ID',
    exp_id          VARCHAR(64)  NULL COMMENT '实验 ID（NULL=全部）',
    status          VARCHAR(16)  NOT NULL COMMENT 'ACTIVE/STOPPED',
    sample_limit    INT          NULL COMMENT '绑定样本上限',
    note            VARCHAR(500) NULL COMMENT '备注',
    created_by      VARCHAR(64)  NULL COMMENT '创建人',
    created_at      DATETIME(6)  NOT NULL COMMENT '创建时间',
    updated_at      DATETIME(6)  NOT NULL COMMENT '更新时间',
    PRIMARY KEY (task_id),
    KEY idx_eval_task_kb (kb_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P23 评估任务';

CREATE TABLE IF NOT EXISTS rag_annotation_ticket (
    ticket_id       BIGINT      NOT NULL AUTO_INCREMENT COMMENT '工单主键',
    task_id         BIGINT      NOT NULL COMMENT '评估任务',
    sample_id       BIGINT      NOT NULL COMMENT '样本',
    assignee        VARCHAR(64) NOT NULL COMMENT '标注人',
    assigner        VARCHAR(64) NULL COMMENT '派单人',
    status          VARCHAR(16) NOT NULL COMMENT 'PENDING/SUBMITTED',
    created_at      DATETIME(6) NOT NULL COMMENT '创建时间',
    updated_at      DATETIME(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (ticket_id),
    UNIQUE KEY uk_ticket_sample_assignee (sample_id, assignee),
    KEY idx_ticket_task (task_id, status),
    KEY idx_ticket_assignee (assignee, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P23 标注工单';

CREATE TABLE IF NOT EXISTS rag_annotation_score (
    score_id        BIGINT       NOT NULL AUTO_INCREMENT COMMENT '打分主键',
    ticket_id       BIGINT       NULL COMMENT '工单（平台管理员直评时为空）',
    sample_id       BIGINT       NOT NULL COMMENT '样本',
    annotator       VARCHAR(64)  NOT NULL COMMENT '标注人',
    recall_score    INT          NOT NULL COMMENT '召回完整性 1-5',
    precision_score INT          NOT NULL COMMENT '结果精准度 1-5',
    usefulness_score INT         NOT NULL COMMENT '答案有用性 1-5',
    remark          VARCHAR(500) NULL COMMENT '备注',
    bad_sample      TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否坏样本',
    bad_type        VARCHAR(32)  NULL COMMENT 'HALLUCINATION/IRRELEVANT/MISSING_DOC',
    created_at      DATETIME(6)  NOT NULL COMMENT '创建时间',
    PRIMARY KEY (score_id),
    UNIQUE KEY uk_score_sample_annotator (sample_id, annotator),
    KEY idx_score_sample (sample_id),
    KEY idx_score_annotator (annotator)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P23 标注打分';
