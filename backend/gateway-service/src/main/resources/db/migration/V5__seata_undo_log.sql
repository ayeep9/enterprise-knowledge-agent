-- ============================================================================
-- P4-2 Seata AT 模式 undo_log 表（feature/distributed-agent 专属）
-- ----------------------------------------------------------------------------
-- 说明：
--   1. Seata AT 模式每个参与全局事务的数据源都需要 undo_log（AT 回滚快照）。
--      本项目三服务共用同一物理 MySQL 库 rag_agent（MySQL 13306），故只需一份 undo_log；
--   2. 仅 gateway-service 跑 Flyway（P1 决策），agent/rag spring.flyway.enabled=false，
--      因此本脚本由 gateway 唯一执行，main 分支 Schema 不受影响（feature 专属）；
--   3. 表结构为 Seata 1.x/2.x AT 官方标准（branch_id + xid 唯一键）。
-- Demo：store.mode=file、tx-service-group=rag-tx-group；
-- Prod：切 Seata Server 集群 + db 存储模式，undo_log 随库水平拆分各建一份。
-- ============================================================================

CREATE TABLE IF NOT EXISTS `undo_log` (
  `branch_id`     BIGINT       NOT NULL COMMENT 'branch transaction id',
  `xid`           VARCHAR(128) NOT NULL COMMENT 'global transaction id',
  `context`       VARCHAR(128) NOT NULL COMMENT 'undo_log context,such as serialization',
  `rollback_info` LONGBLOB     NOT NULL COMMENT 'rollback info',
  `log_status`    INT          NOT NULL COMMENT '0:normal status,1:defense status',
  `log_created`   DATETIME(6)  NOT NULL COMMENT 'create datetime',
  `log_modified`  DATETIME(6)  NOT NULL COMMENT 'modify datetime',
  UNIQUE KEY `ux_undo_log` (`xid`, `branch_id`)
) ENGINE = InnoDB AUTO_INCREMENT = 1 DEFAULT CHARSET = utf8mb4 COMMENT ='AT transaction mode undo table';
