-- =============================================================================
-- V6：P12 工具调用审计表 agent_tool_audit
-- -----------------------------------------------------------------------------
-- 用途：记录每次工具调用（成功/失败）的调用人、工具、脱敏入参/出参摘要、耗时、
--       结果与异常类型，支撑 /internal/tool-audit/list 分页审计查询。
-- 索引：user_id + create_time、tool_name + create_time、create_time（分页排序）。
-- 幂等：CREATE TABLE IF NOT EXISTS；存量库由 Flyway 在启动时自动补表。
-- 说明：工具入参/出参在上游（P11 ToolRedactor）已脱敏，本表不存明文敏感信息。
-- =============================================================================
CREATE TABLE IF NOT EXISTS agent_tool_audit (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    trace_id       VARCHAR(64)   DEFAULT NULL COMMENT '链路 ID（MDC traceId）',
    session_id     BIGINT        DEFAULT NULL COMMENT '会话 ID',
    tool_name      VARCHAR(64)   NOT NULL COMMENT '工具标识（@Tool 名）',
    user_id        VARCHAR(64)   NOT NULL COMMENT '调用人',
    success        TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '结果：1=成功 0=失败',
    error_type     VARCHAR(32)   DEFAULT NULL COMMENT '异常类型（INVALID_ARGUMENT/FORBIDDEN/RATE_LIMITED/...）',
    error_message  VARCHAR(500)  DEFAULT NULL COMMENT '异常信息（脱敏）',
    input_summary  VARCHAR(500)  DEFAULT NULL COMMENT '入参摘要（脱敏+截断）',
    output_summary VARCHAR(1000) DEFAULT NULL COMMENT '出参摘要（脱敏+截断）',
    latency_ms     INT           DEFAULT NULL COMMENT '耗时（毫秒）',
    create_time    DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '发生时间',
    PRIMARY KEY (id),
    KEY idx_audit_user_time (user_id, create_time),
    KEY idx_audit_tool_time (tool_name, create_time),
    KEY idx_audit_create_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='工具调用审计（P12）';
