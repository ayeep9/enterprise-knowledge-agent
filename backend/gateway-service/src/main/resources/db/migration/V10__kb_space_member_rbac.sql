-- =============================================================================
-- V10：P19 知识库空间生命周期 + 成员 RBAC + 空间配额
-- -----------------------------------------------------------------------------
-- 变更：
--   1) kb_space 追加 status / description / updated_at / deleted_at / deleted_by
--      （历史行 status 为空，运行期按 ACTIVE 处理；此处回填 ACTIVE）；
--   2) 新增 kb_space_member：一行 = 用户在空间的角色，唯一键 (kb_id, user_id)；
--   3) 新增 kb_space_quota：一行 = 空间自定义配额，0 表示不限；
--   4) 存量 owner 自动补登为 OWNER 成员（硬约束 1：无需手工改库）。
-- 说明：
--   - 不改动 kb_import_task（P17）与 kb_doc_snapshot（P18）表结构；
--   - 空间软删除只置 status=DELETED，不物理删除；已回收文档由 P18 TTL 收敛；
--   - 角色取值为 OWNER / ADMIN / EDITOR / READER，等级 4/3/2/1。
-- =============================================================================
ALTER TABLE kb_space
    ADD COLUMN status      VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '空间状态：ACTIVE/DISABLED/DELETED',
    ADD COLUMN description VARCHAR(512) NULL COMMENT '空间描述（P19）',
    ADD COLUMN updated_at  DATETIME(3)  NULL COMMENT '更新时间（P19）',
    ADD COLUMN deleted_at  DATETIME(3)  NULL COMMENT '软删除时间（P19）',
    ADD COLUMN deleted_by  VARCHAR(64)  NULL COMMENT '软删除操作人（P19）',
    ADD INDEX idx_kb_space_status (status);

CREATE TABLE IF NOT EXISTS kb_space_member (
    id         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    kb_id      VARCHAR(64) NOT NULL COMMENT '知识库空间 ID',
    user_id    VARCHAR(64) NOT NULL COMMENT '成员用户 ID',
    role       VARCHAR(16) NOT NULL COMMENT '角色：OWNER/ADMIN/EDITOR/READER',
    granted_by VARCHAR(64) DEFAULT NULL COMMENT '授权人',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at DATETIME(3) DEFAULT NULL COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_kb_member (kb_id, user_id),
    KEY idx_kb_member_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='知识库空间成员 RBAC（P19）';

CREATE TABLE IF NOT EXISTS kb_space_quota (
    kb_id             VARCHAR(64) NOT NULL COMMENT '知识库空间 ID',
    max_documents     INT         DEFAULT NULL COMMENT '文档数量上限（0=不限）',
    max_chunks        INT         DEFAULT NULL COMMENT '分片总数上限（0=不限）',
    max_storage_bytes BIGINT      DEFAULT NULL COMMENT '存储字节上限（0=不限）',
    updated_by        VARCHAR(64) DEFAULT NULL COMMENT '最后修改人',
    updated_at        DATETIME(3) DEFAULT NULL COMMENT '更新时间',
    PRIMARY KEY (kb_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='知识库空间配额（P19）';

INSERT INTO kb_space_member (kb_id, user_id, role, granted_by, created_at, updated_at)
SELECT s.kb_id, s.owner_id, 'OWNER', s.owner_id, COALESCE(s.created_at, CURRENT_TIMESTAMP(3)), CURRENT_TIMESTAMP(3)
FROM kb_space s
WHERE NOT EXISTS (
    SELECT 1 FROM kb_space_member m WHERE m.kb_id = s.kb_id AND m.user_id = s.owner_id
);
