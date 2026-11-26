-- =============================================================================
-- 企业私有知识库 Agent —— MySQL 初始化脚本（design-contract.md §6 冻结表结构）
-- 挂载点：/docker-entrypoint-initdb.d/init.sql
-- 执行时机：仅当 rag-mysql-data 数据卷为空（首次初始化）时执行一次；重复启动不重跑。
-- 幂等性：全部 CREATE TABLE IF NOT EXISTS + INSERT IGNORE，可安全重复执行。
-- 字符集：utf8mb4 / utf8mb4_general_ci。
-- -----------------------------------------------------------------------------
-- [P2 项5 变更说明] 表结构已由 Flyway 版本化托管：
--   - 后端迁移文件位于 backend/src/main/resources/db/migration/：
--       V1__init.sql（本文件 8 表 + 种子的等价迁移）
--       V2__approval_async_execution.sql（approvals 增加异步执行状态列）
--   - 本 init.sql 保留为「全新容器首次初始化」的独立参考副本（docker-compose 挂载不变）；
--     运行期 schema 变更一律走 Flyway，不再用 ddl-auto=update。
--   - 双轨一致：本文件 = V1 的表结构基线；V2 的新列由 Flyway 在启动时补列。
-- =============================================================================

CREATE DATABASE IF NOT EXISTS rag_agent
  CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE rag_agent;

-- -----------------------------------------------------------------------------
-- 用户表：演示鉴权用户（契约 §6：alice=管理员，bob=普通成员）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS users (
  user_id      VARCHAR(64)  NOT NULL COMMENT '用户ID（演示用 alice/bob）',
  display_name VARCHAR(100) NOT NULL COMMENT '展示名',
  role         VARCHAR(32)  NOT NULL DEFAULT 'MEMBER' COMMENT '角色：ADMIN/MEMBER',
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='演示用户表';

-- -----------------------------------------------------------------------------
-- 文档表：上传文档元数据（status: PROCESSING/PROCESSED/FAILED）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS documents (
  doc_id      BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '文档ID',
  title       VARCHAR(512) NOT NULL COMMENT '文档标题',
  filename    VARCHAR(512) NOT NULL COMMENT '原始文件名',
  file_path   VARCHAR(1024) DEFAULT NULL COMMENT '对象存储路径（MinIO key）',
  owner_id    VARCHAR(64)  NOT NULL COMMENT '上传者 user_id',
  status      VARCHAR(32)  NOT NULL DEFAULT 'PROCESSING' COMMENT '处理状态',
  chunk_count INT          NOT NULL DEFAULT 0 COMMENT '切片数量',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (doc_id),
  KEY idx_documents_owner (owner_id),
  KEY idx_documents_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='文档元数据表';

-- -----------------------------------------------------------------------------
-- 文档权限表：显式授权（owner 隐式有权限，无需在此插入）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS doc_permission (
  id      BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  doc_id  BIGINT UNSIGNED NOT NULL COMMENT '文档ID',
  user_id VARCHAR(64)     NOT NULL COMMENT '被授权用户',
  PRIMARY KEY (id),
  UNIQUE KEY uk_doc_user (doc_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='文档显式授权表';

-- -----------------------------------------------------------------------------
-- 会话表：一次多轮对话
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS sessions (
  session_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  user_id    VARCHAR(64) NOT NULL COMMENT '会话所属用户',
  title      VARCHAR(512) DEFAULT NULL COMMENT '会话标题',
  created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (session_id),
  KEY idx_sessions_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='对话会话表';

-- -----------------------------------------------------------------------------
-- 聊天消息表：会话内的每一轮消息（role: user/assistant/tool）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS chat_messages (
  message_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  session_id BIGINT UNSIGNED NOT NULL COMMENT '所属会话',
  role       VARCHAR(32)  NOT NULL COMMENT '消息角色',
  content    MEDIUMTEXT   NOT NULL COMMENT '消息正文',
  token_count INT         NOT NULL DEFAULT 0 COMMENT 'token 数',
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (message_id),
  KEY idx_messages_session (session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='聊天消息表';

-- -----------------------------------------------------------------------------
-- 审批表：HITL 高危工具人工审批（status: PENDING/APPROVED/REJECTED）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS approvals (
  approval_id  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  task_id      VARCHAR(128) DEFAULT NULL COMMENT '关联 Agent 任务ID',
  action       VARCHAR(128) NOT NULL COMMENT '待审批动作',
  params       TEXT         COMMENT '动作参数(JSON)',
  target       VARCHAR(255) DEFAULT NULL COMMENT '操作目标',
  reason       VARCHAR(1024) DEFAULT NULL COMMENT '申请理由',
  status       VARCHAR(32)  NOT NULL DEFAULT 'PENDING' COMMENT '审批状态',
  requester_id VARCHAR(64)  NOT NULL COMMENT '申请人',
  approver_id  VARCHAR(64)  DEFAULT NULL COMMENT '审批人',
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  resolved_at  DATETIME     DEFAULT NULL COMMENT '处理时间',
  PRIMARY KEY (approval_id),
  KEY idx_approvals_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='人工审批表';

-- -----------------------------------------------------------------------------
-- 坏案例表：幻觉/答错案例登记（P3 可观测与评测）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS bad_cases (
  bad_case_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  question    VARCHAR(1024) NOT NULL COMMENT '问题',
  type        VARCHAR(64)   DEFAULT NULL COMMENT '坏例类型',
  detail      TEXT          COMMENT '详情',
  created_at  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (bad_case_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='坏案例表';

-- -----------------------------------------------------------------------------
-- 工具调用记录表：Agent 每次工具调用留痕（可观测 trace）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS tool_records (
  record_id  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  trace_id   VARCHAR(128) NOT NULL COMMENT '链路追踪ID',
  session_id BIGINT UNSIGNED DEFAULT NULL COMMENT '所属会话',
  tool_name  VARCHAR(128) NOT NULL COMMENT '工具名',
  input      TEXT         COMMENT '入参(JSON)',
  output     TEXT         COMMENT '出参摘要(JSON)',
  latency_ms INT          NOT NULL DEFAULT 0 COMMENT '耗时(毫秒)',
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (record_id),
  KEY idx_tool_records_trace (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='工具调用记录表';

-- -----------------------------------------------------------------------------
-- P12：工具调用审计表（agent_tool_audit；等价于 Flyway V6__agent_tool_audit.sql）
-- 说明：仅「全新数据卷首次初始化」时由本脚本建表；存量库由 Flyway 启动补表。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS agent_tool_audit (
  id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  trace_id       VARCHAR(64)   DEFAULT NULL COMMENT '链路ID',
  session_id     BIGINT        DEFAULT NULL COMMENT '会话ID',
  tool_name      VARCHAR(64)   NOT NULL COMMENT '工具标识',
  user_id        VARCHAR(64)   NOT NULL COMMENT '调用人',
  success        TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '1=成功 0=失败',
  error_type     VARCHAR(32)   DEFAULT NULL COMMENT '异常类型',
  error_message  VARCHAR(500)  DEFAULT NULL COMMENT '异常信息(脱敏)',
  input_summary  VARCHAR(500)  DEFAULT NULL COMMENT '入参摘要(脱敏)',
  output_summary VARCHAR(1000) DEFAULT NULL COMMENT '出参摘要(脱敏)',
  latency_ms     INT           DEFAULT NULL COMMENT '耗时(毫秒)',
  create_time    DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '发生时间',
  PRIMARY KEY (id),
  KEY idx_audit_user_time (user_id, create_time),
  KEY idx_audit_tool_time (tool_name, create_time),
  KEY idx_audit_create_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='工具调用审计表(P12)';

-- -----------------------------------------------------------------------------
-- 种子用户（幂等 INSERT IGNORE）：alice=管理员 / bob=普通成员
-- -----------------------------------------------------------------------------
INSERT IGNORE INTO users (user_id, display_name, role) VALUES
  ('alice', '爱丽丝（管理员）', 'ADMIN'),
  ('bob',   '鲍勃（普通成员）', 'MEMBER');

-- -----------------------------------------------------------------------------
-- P13：会话持久化表（agent_session / agent_session_message；等价于 Flyway V7）
-- 说明：仅「全新数据卷首次初始化」时由本脚本建表；存量库由 Flyway 启动补表。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS agent_session (
  id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  user_id          VARCHAR(64)  NOT NULL COMMENT '归属用户',
  title            VARCHAR(200) DEFAULT NULL COMMENT '会话标题',
  status           VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/ARCHIVED/EXPIRED/DELETED',
  message_count    INT          NOT NULL DEFAULT 0 COMMENT '消息总条数',
  char_count       INT          NOT NULL DEFAULT 0 COMMENT '有效字符数',
  compressed_count INT          NOT NULL DEFAULT 0 COMMENT '已折叠条数',
  compress_count   INT          NOT NULL DEFAULT 0 COMMENT '压缩次数',
  compressed_at    DATETIME(3)  DEFAULT NULL COMMENT '最近压缩时间',
  created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  updated_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  expire_at        DATETIME(3)  DEFAULT NULL COMMENT '过期时间',
  deleted          TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '软删除标记',
  deleted_at       DATETIME(3)  DEFAULT NULL COMMENT '删除时间',
  PRIMARY KEY (id),
  KEY idx_session_user (user_id, updated_at),
  KEY idx_session_expire (expire_at),
  KEY idx_session_status (status, deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话表(P13)';

CREATE TABLE IF NOT EXISTS agent_session_message (
  id          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
  session_id  BIGINT      NOT NULL COMMENT '会话ID',
  seq         INT         NOT NULL DEFAULT 0 COMMENT '会话内序号(摘要行=0)',
  role        VARCHAR(32) NOT NULL COMMENT '消息角色',
  content     MEDIUMTEXT  COMMENT 'ChatMessage JSON',
  char_count  INT         NOT NULL DEFAULT 0 COMMENT '字符数',
  compressed  TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否已折叠',
  created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '写入时间',
  PRIMARY KEY (id),
  KEY idx_msg_session_seq (session_id, seq),
  KEY idx_msg_session_time (session_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话消息表(P13)';

-- -----------------------------------------------------------------------------
-- P17：知识库异步导入流水线表（kb_space / kb_import_task；等价于 Flyway V8）
-- 说明：仅「全新数据卷首次初始化」时由本脚本建表；存量库由 Flyway 启动补表。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS kb_space (
  kb_id      VARCHAR(64) NOT NULL COMMENT '知识库空间ID',
  name       VARCHAR(200) DEFAULT NULL COMMENT '空间名称',
  owner_id   VARCHAR(64) NOT NULL COMMENT '所有者',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  PRIMARY KEY (kb_id),
  KEY idx_kb_space_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='知识库空间(P17)';

CREATE TABLE IF NOT EXISTS kb_import_task (
  id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  kb_id        VARCHAR(64)  NOT NULL COMMENT '知识库空间ID',
  owner_id     VARCHAR(64)  NOT NULL COMMENT '上传者',
  filename     VARCHAR(512) DEFAULT NULL COMMENT '原始文件名',
  title        VARCHAR(512) DEFAULT NULL COMMENT '标题',
  object_name  VARCHAR(1024) DEFAULT NULL COMMENT 'MinIO对象名',
  content_type VARCHAR(128) DEFAULT NULL COMMENT '内容类型',
  file_size    BIGINT       DEFAULT NULL COMMENT '文件大小',
  trace_id     VARCHAR(64)  DEFAULT NULL COMMENT '追踪ID',
  status       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT '任务状态',
  error_type   VARCHAR(64)  DEFAULT NULL COMMENT '异常分类',
  error_msg    VARCHAR(1000) DEFAULT NULL COMMENT '失败原因',
  retry_count  INT          NOT NULL DEFAULT 0 COMMENT '重试次数',
  doc_id       BIGINT       DEFAULT NULL COMMENT '文档ID',
  chunk_total  INT          NOT NULL DEFAULT 0 COMMENT '分片总数',
  chunk_done   INT          NOT NULL DEFAULT 0 COMMENT '入库分片数',
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  finished_at  DATETIME(3)  DEFAULT NULL COMMENT '终态时间',
  PRIMARY KEY (id),
  KEY idx_kb_task_owner (owner_id, id),
  KEY idx_kb_task_status (status, id),
  KEY idx_kb_task_trace (trace_id),
  KEY idx_kb_task_kb (kb_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='导入任务(P17)';

-- -----------------------------------------------------------------------------
-- P18：文档版本快照（kb_doc_snapshot；等价于 Flyway V9）
-- 说明：documents 的 kb_id/clean_state/clean_error/current_version 由 Flyway V9
--       统一 ALTER 补齐（新装与存量库同路径），此处只建快照表。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS kb_doc_snapshot (
  snapshot_id  BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  doc_id       BIGINT        NOT NULL COMMENT '文档ID',
  kb_id        VARCHAR(64)   DEFAULT NULL COMMENT '知识库空间ID',
  version      INT           NOT NULL COMMENT '版本号',
  object_name  VARCHAR(1024) NOT NULL COMMENT '快照对象名(MinIO独立路径)',
  filename     VARCHAR(512)  DEFAULT NULL COMMENT '原始文件名',
  file_size    BIGINT        DEFAULT NULL COMMENT '文件大小',
  content_type VARCHAR(128)  DEFAULT NULL COMMENT '内容类型',
  reason       VARCHAR(32)   DEFAULT NULL COMMENT '生成原因:OVERWRITE/ROLLBACK',
  created_by   VARCHAR(64)   DEFAULT NULL COMMENT '操作人',
  created_at   DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  PRIMARY KEY (snapshot_id),
  KEY idx_kb_snapshot_doc (doc_id, version),
  KEY idx_kb_snapshot_kb (kb_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='文档版本快照(P18)';
-- -----------------------------------------------------------------------------
-- P19：知识库空间成员 RBAC + 空间配额（kb_space_member / kb_space_quota）
-- 说明：kb_space 的 status/description/updated_at/deleted_at/deleted_by 由 Flyway V10
--       统一 ALTER 补齐（新装与存量库同路径），此处只建成员表与配额表；
--       存量 owner 的 OWNER 成员行同样由 V10 的 INSERT ... SELECT 补齐。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS kb_space_member (
  id         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
  kb_id      VARCHAR(64) NOT NULL COMMENT '知识库空间ID',
  user_id    VARCHAR(64) NOT NULL COMMENT '成员用户ID',
  role       VARCHAR(16) NOT NULL COMMENT '角色:OWNER/ADMIN/EDITOR/READER',
  granted_by VARCHAR(64) DEFAULT NULL COMMENT '授权人',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  updated_at DATETIME(3) DEFAULT NULL COMMENT '更新时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_kb_member (kb_id, user_id),
  KEY idx_kb_member_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='知识库空间成员RBAC(P19)';

CREATE TABLE IF NOT EXISTS kb_space_quota (
  kb_id             VARCHAR(64) NOT NULL COMMENT '知识库空间ID',
  max_documents     INT         DEFAULT NULL COMMENT '文档数量上限(0=不限)',
  max_chunks        INT         DEFAULT NULL COMMENT '分片总数上限(0=不限)',
  max_storage_bytes BIGINT      DEFAULT NULL COMMENT '存储字节上限(0=不限)',
  updated_by        VARCHAR(64) DEFAULT NULL COMMENT '最后修改人',
  updated_at        DATETIME(3) DEFAULT NULL COMMENT '更新时间',
  PRIMARY KEY (kb_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='知识库空间配额(P19)';


-- -----------------------------------------------------------------------------
-- P23：检索质量评估（样本 / 任务 / 标注工单 / 打分明细）
-- 说明：与 Flyway V11 完全一致；四表独立，不建外键，TRUNCATE 即可清理。
-- -----------------------------------------------------------------------------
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
    source            VARCHAR(24)  NULL COMMENT 'P24 样本来源 AUTO_SAMPLE/USER_FEEDBACK',
    feedback_type     VARCHAR(24)  NULL COMMENT 'P24 反馈类型',
    session_id        VARCHAR(64)  NULL COMMENT 'P24 反馈所属会话',
    message_id        VARCHAR(128) NULL COMMENT 'P24 反馈所属消息',
    feedback_operator VARCHAR(64)  NULL COMMENT 'P24 反馈提交人',
    mining_label      VARCHAR(128) NULL COMMENT 'P29 难例标签(逗号分隔)',
    mining_level      VARCHAR(16)  NULL COMMENT 'P29 难例等级 CRITICAL/HIGH/MEDIUM',
    export_batch_id   VARCHAR(64)  NULL COMMENT 'P29 导出批次 ID',
    PRIMARY KEY (sample_id),
    KEY idx_sample_kb_time (kb_id, created_at),
    KEY idx_sample_task (task_id),
    KEY idx_sample_exp (exp_id, version),
    KEY idx_sample_source (source, created_at),
    KEY idx_sample_session (session_id),
    KEY idx_sample_mining (mining_label),
    KEY idx_sample_export (export_batch_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P23/P24/P29 检索样本(含反馈回流/挖掘标签)';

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

-- ============================================================================
-- P29 增量重索引任务：rag_reindex_task（Flyway V16）
-- ----------------------------------------------------------------------------
-- 幂等指纹 kb_id + window_fingerprint；冷却 cooldown_until；状态
-- PENDING/RUNNING/SUCCESS/FAILED/CANCELLED，手动撤销置 CANCELLED 留痕。
-- 回滚：DROP TABLE rag_reindex_task（不影响样本与在线链路）。
-- ============================================================================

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

-- ============================================================================
-- P25 检索异常诊断引擎：告警工单表 rag_alarm_ticket（Flyway V13）
-- ----------------------------------------------------------------------------
-- 一行 = 一条规则命中的可追踪工单：
--   space_id / exp_id / exp_version / strategy_sig 定位影响面；
--   root_cause_type + trigger_rule 记录根因与细粒度规则；
--   threshold_value + current_value + metric_json + sample_snapshot 支撑离线复现；
--   status（OPEN/SILENCED/RESOLVED）+ silence_until + operator + handle_note 记录流转；
--   repeat_count 记录降噪窗口内的合并次数，push_state 记录推送结果。
-- 存量数据：不回填、不批量生成历史告警（避免告警风暴）。
-- 回滚：DROP TABLE rag_alarm_ticket（不影响 sample/会话/审计表）。
-- ============================================================================

CREATE TABLE IF NOT EXISTS rag_alarm_ticket (
    ticket_id       BIGINT       NOT NULL AUTO_INCREMENT COMMENT '工单主键',
    space_id        VARCHAR(64)  NOT NULL COMMENT '空间（全局规则为 __global__）',
    exp_id          VARCHAR(64)  NULL COMMENT '实验 ID',
    exp_version     VARCHAR(64)  NULL COMMENT '实验版本',
    strategy_sig    VARCHAR(64)  NULL COMMENT '融合策略签名',
    root_cause_type VARCHAR(32)  NOT NULL COMMENT '根因 LOW_RECALL/HIGH_NEG_FEEDBACK/CACHE_HIT_DROP/QUERY_TIMEOUT_SPIKE/INDEX_ABNORMAL/STRATEGY_DIVERGENCE/UNKNOWN',
    trigger_rule    VARCHAR(64)  NOT NULL COMMENT '触发规则名',
    threshold_value DOUBLE       NULL COMMENT '触发阈值',
    current_value   DOUBLE       NULL COMMENT '当前指标值',
    metric_json     LONGTEXT     NULL COMMENT '指标快照 JSON',
    sample_snapshot LONGTEXT     NULL COMMENT '样本快照 JSON（sampleId/traceId/query）',
    status          VARCHAR(16)  NOT NULL COMMENT 'OPEN/SILENCED/RESOLVED',
    operator        VARCHAR(64)  NULL COMMENT '处理人/静默操作人',
    create_time     DATETIME(6)  NOT NULL COMMENT '创建时间',
    last_seen_time  DATETIME(6)  NULL COMMENT '最近命中时间',
    update_time     DATETIME(6)  NULL COMMENT '更新时间',
    silence_until   DATETIME(6)  NULL COMMENT '静默截止时间',
    resolved_at     DATETIME(6)  NULL COMMENT '处理完成时间',
    handle_note     VARCHAR(500) NULL COMMENT '处理备注',
    repeat_count    INT          NULL COMMENT '合并次数（1=首次）',
    push_state      VARCHAR(16)  NULL COMMENT 'PENDING/PUSHED/FAILED/SKIPPED',
    PRIMARY KEY (ticket_id),
    KEY idx_alarm_space_time (space_id, create_time),
    KEY idx_alarm_status_time (status, create_time),
    KEY idx_alarm_root_cause (root_cause_type, create_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P25 检索异常告警工单';