-- =============================================================================
-- V14__rag_agent_snapshot.sql（P26 双编排引擎：HITL 会话快照）
-- 职责：SpringAI Alibaba 主引擎触发高危工具时冻结会话上下文，审批通过后据此续跑。
-- 回滚：DROP TABLE IF EXISTS rag_agent_snapshot;
-- =============================================================================
CREATE TABLE IF NOT EXISTS rag_agent_snapshot (
    snapshot_id     BIGINT       NOT NULL AUTO_INCREMENT COMMENT '快照 ID',
    task_id         VARCHAR(128) NOT NULL COMMENT 'Agent 任务 ID（=traceId，与 approvals.task_id 对齐）',
    session_id      BIGINT       NULL COMMENT '会话 ID',
    user_id         VARCHAR(64)  NULL COMMENT '会话所属用户',
    engine          VARCHAR(64)  NOT NULL DEFAULT 'spring-ai-alibaba' COMMENT '产生快照的引擎类型',
    status          VARCHAR(32)  NOT NULL DEFAULT 'PENDING_APPROVAL' COMMENT 'PENDING_APPROVAL/APPROVED/REJECTED/RESUMED/EXPIRED',
    query_text      MEDIUMTEXT   NULL COMMENT '用户原始问题',
    messages_json   MEDIUMTEXT   NULL COMMENT 'SpringAI 对话记忆快照（JSON 数组）',
    pending_tool    VARCHAR(128) NULL COMMENT '待审批工具名',
    pending_args    MEDIUMTEXT   NULL COMMENT '待审批工具参数（JSON）',
    approval_id     BIGINT       NULL COMMENT '关联审批单 ID',
    resume_count    INT          NOT NULL DEFAULT 0 COMMENT '恢复执行次数',
    final_answer    MEDIUMTEXT   NULL COMMENT '恢复/终止后的最终回答',
    create_time     DATETIME(6)  NULL COMMENT '创建时间',
    update_time     DATETIME(6)  NULL COMMENT '更新时间',
    version         BIGINT       NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (snapshot_id),
    UNIQUE KEY uk_snapshot_task (task_id),
    KEY idx_snapshot_approval (approval_id),
    KEY idx_snapshot_status (status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P26 HITL 会话快照（SpringAI 引擎审批挂起/恢复）';
