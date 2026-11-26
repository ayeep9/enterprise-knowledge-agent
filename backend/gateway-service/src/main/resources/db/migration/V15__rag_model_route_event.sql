-- =============================================================================
-- V15__rag_model_route_event.sql（P28 多模型池路由：路由/熔断审计）
-- 职责：记录路由决策、熔断迁移、手动切流、健康探测失败事件（关联 trace_id）。
-- 回滚：DROP TABLE IF EXISTS rag_model_route_event;
-- =============================================================================
CREATE TABLE IF NOT EXISTS rag_model_route_event (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    event_type  VARCHAR(32)  NOT NULL COMMENT 'CIRCUIT_OPEN/CIRCUIT_CLOSE/CIRCUIT_HALF_OPEN/MANUAL_SWITCH/HEALTH_DOWN',
    engine_mode VARCHAR(32)  NULL COMMENT '引擎：spring-ai-alibaba / self-built',
    model_id    VARCHAR(64)  NULL COMMENT '模型 ID',
    detail      MEDIUMTEXT   NULL COMMENT '事件详情（原因/操作人/探测结果）',
    trace_id    VARCHAR(64)  NULL COMMENT '链路 ID',
    create_time DATETIME(6)  NULL COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_route_event_time (create_time),
    KEY idx_route_event_model (engine_mode, model_id),
    KEY idx_route_event_type (event_type)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'P28 模型路由与熔断审计事件';
