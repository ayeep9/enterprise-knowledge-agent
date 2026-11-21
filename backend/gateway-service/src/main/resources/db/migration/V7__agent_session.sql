-- =============================================================================
-- V7：P13 会话持久化表 agent_session / agent_session_message
-- -----------------------------------------------------------------------------
-- 用途：多轮对话上下文落库（sessionId + userId 绑定）、快照/分页回溯、
--       记忆压缩摘要行（role=SUMMARY, seq=0）与 TTL 过期淘汰。
-- 索引：user_id（会话列表）、expire_at（TTL 扫描）、session_id（消息加载）。
-- 幂等：CREATE TABLE IF NOT EXISTS；存量库由 Flyway 启动自动补表。
-- 说明：消息内容存 LangChain4j ChatMessage JSON，System/User/Ai/ToolExecutionResult 无损。
-- =============================================================================
CREATE TABLE IF NOT EXISTS agent_session (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键（数字，对齐 agent_tool_audit.session_id）',
    user_id          VARCHAR(64)  NOT NULL COMMENT '归属用户',
    title            VARCHAR(200) DEFAULT NULL COMMENT '会话标题',
    status           VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/ARCHIVED/EXPIRED/DELETED',
    message_count    INT          NOT NULL DEFAULT 0 COMMENT '消息总条数（含已折叠）',
    char_count       INT          NOT NULL DEFAULT 0 COMMENT '有效消息字符数（压缩阈值判定）',
    compressed_count INT          NOT NULL DEFAULT 0 COMMENT '已折叠条数',
    compress_count   INT          NOT NULL DEFAULT 0 COMMENT '压缩次数',
    compressed_at    DATETIME(3)  DEFAULT NULL COMMENT '最近压缩时间',
    created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    expire_at        DATETIME(3)  DEFAULT NULL COMMENT '过期时间（每次追加滑动顺延）',
    deleted          TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '软删除标记',
    deleted_at       DATETIME(3)  DEFAULT NULL COMMENT '删除时间',
    PRIMARY KEY (id),
    KEY idx_session_user (user_id, updated_at),
    KEY idx_session_expire (expire_at),
    KEY idx_session_status (status, deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='会话持久化（P13）';

CREATE TABLE IF NOT EXISTS agent_session_message (
    id          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    session_id  BIGINT      NOT NULL COMMENT '会话 ID',
    seq         INT         NOT NULL DEFAULT 0 COMMENT '会话内序号（摘要行固定 0）',
    role        VARCHAR(32) NOT NULL COMMENT 'SYSTEM/USER/AI/TOOL_EXECUTION_RESULT/SUMMARY',
    content     MEDIUMTEXT  COMMENT 'ChatMessage JSON（LangChain4j 序列化）',
    char_count  INT         NOT NULL DEFAULT 0 COMMENT '文本字符数',
    compressed  TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否已被折叠为摘要',
    created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '写入时间',
    PRIMARY KEY (id),
    KEY idx_msg_session_seq (session_id, seq),
    KEY idx_msg_session_time (session_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='会话持久化（P13）';
