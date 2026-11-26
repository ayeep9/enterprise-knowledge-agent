-- P30 多租户隔离：25 张业务表追加 tenant_id（存量回填默认租户），新增租户主表与平台角色

ALTER TABLE agent_session ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE agent_session_message ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE agent_tool_audit ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE approvals ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE bad_cases ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE chat_messages ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE doc_permission ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE documents ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE kb_doc_snapshot ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE kb_import_task ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE kb_space ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE kb_space_member ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE kb_space_quota ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_agent_snapshot ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_alarm_ticket ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_annotation_score ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_annotation_ticket ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_evaluation_task ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_model_route_event ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_reindex_task ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE rag_retrieval_sample ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE recycle_outbox ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE sessions ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE tool_records ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';
ALTER TABLE users ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default' COMMENT 'P30 所属租户';

CREATE INDEX idx_agent_session_tenant ON agent_session (tenant_id);
CREATE INDEX idx_agent_session_message_tenant ON agent_session_message (tenant_id);
CREATE INDEX idx_agent_tool_audit_tenant ON agent_tool_audit (tenant_id);
CREATE INDEX idx_approvals_tenant ON approvals (tenant_id);
CREATE INDEX idx_bad_cases_tenant ON bad_cases (tenant_id);
CREATE INDEX idx_chat_messages_tenant ON chat_messages (tenant_id);
CREATE INDEX idx_doc_permission_tenant ON doc_permission (tenant_id);
CREATE INDEX idx_documents_tenant ON documents (tenant_id);
CREATE INDEX idx_kb_doc_snapshot_tenant ON kb_doc_snapshot (tenant_id);
CREATE INDEX idx_kb_import_task_tenant ON kb_import_task (tenant_id);
CREATE INDEX idx_kb_space_tenant ON kb_space (tenant_id);
CREATE INDEX idx_kb_space_member_tenant ON kb_space_member (tenant_id);
CREATE INDEX idx_kb_space_quota_tenant ON kb_space_quota (tenant_id);
CREATE INDEX idx_rag_agent_snapshot_tenant ON rag_agent_snapshot (tenant_id);
CREATE INDEX idx_rag_alarm_ticket_tenant ON rag_alarm_ticket (tenant_id);
CREATE INDEX idx_rag_annotation_score_tenant ON rag_annotation_score (tenant_id);
CREATE INDEX idx_rag_annotation_ticket_tenant ON rag_annotation_ticket (tenant_id);
CREATE INDEX idx_rag_evaluation_task_tenant ON rag_evaluation_task (tenant_id);
CREATE INDEX idx_rag_model_route_event_tenant ON rag_model_route_event (tenant_id);
CREATE INDEX idx_rag_reindex_task_tenant ON rag_reindex_task (tenant_id);
CREATE INDEX idx_rag_retrieval_sample_tenant ON rag_retrieval_sample (tenant_id);
CREATE INDEX idx_recycle_outbox_tenant ON recycle_outbox (tenant_id);
CREATE INDEX idx_sessions_tenant ON sessions (tenant_id);
CREATE INDEX idx_tool_records_tenant ON tool_records (tenant_id);
CREATE INDEX idx_users_tenant ON users (tenant_id);

ALTER TABLE users ADD COLUMN tenant_role VARCHAR(32) NOT NULL DEFAULT 'MEMBER' COMMENT 'P30 平台角色';

CREATE TABLE rag_tenant (
  id BIGINT NOT NULL AUTO_INCREMENT,
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户业务 ID',
  name VARCHAR(128) NOT NULL COMMENT '租户名称',
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/DISABLED',
  doc_limit BIGINT NULL COMMENT '文档总量配额',
  chunk_limit BIGINT NULL COMMENT '分片总量配额',
  session_limit BIGINT NULL COMMENT '会话总量配额',
  export_daily_limit BIGINT NULL COMMENT '每日导出次数配额',
  model_daily_limit BIGINT NULL COMMENT '每日模型调用配额',
  grayscale_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT 'P30 灰度开关',
  create_time DATETIME NULL,
  update_time DATETIME NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_rag_tenant_tenant_id (tenant_id)
 ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='P30 租户主表';

INSERT INTO rag_tenant (tenant_id, name, status, doc_limit, chunk_limit, session_limit, export_daily_limit, model_daily_limit, grayscale_enabled, create_time, update_time)
VALUES ('tenant-default', '默认租户', 'ACTIVE', 1000, 100000, 10000, 200, 100000, 1, NOW(), NOW()),
       ('tenant-b', '示例租户B', 'ACTIVE', 500, 50000, 5000, 100, 50000, 1, NOW(), NOW());

UPDATE users SET tenant_id = 'tenant-default' WHERE tenant_id IS NULL OR tenant_id = '';
UPDATE users SET tenant_role = 'PLATFORM_ADMIN' WHERE user_id = 'alice';
UPDATE users SET tenant_role = 'MEMBER' WHERE user_id = 'bob';
