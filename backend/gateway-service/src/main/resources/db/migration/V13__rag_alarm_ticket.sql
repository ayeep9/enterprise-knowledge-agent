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
