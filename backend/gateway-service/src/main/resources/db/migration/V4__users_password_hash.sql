-- =============================================================================
-- V4__users_password_hash.sql —— R2 阶段B 观察#2-B1：BCrypt 密码哈希
-- -----------------------------------------------------------------------------
-- 内容：users 表新增 password_hash 列，存储 BCrypt 哈希（不是明文密码）。
--   - VARCHAR(60)：BCrypt 输出固定 60 字符（$2a$10$ + 22 salt + 31 hash = 60）；
--   - NULL：该用户尚未设置密码，登录返回 PASSWORD_NOT_SET(1006)；
--   - 历史 users 行（V1 种子 alice/bob）由 DataSeeder 启动时幂等 backfill
--     演示默认密码 rag123456 的 BCrypt 哈希（见 docs/prod-p4b.md，不写死在 SQL 里，
--     因为 BCrypt 每次盐不同，且应用内生成便于测试断言）。
-- 幂等说明：ALTER TABLE ... ADD COLUMN 在既有库执行一次；Flyway 以
--   flyway_schema_history 记录 version=4，重启不重复执行（baseline-on-migrate 兼容存量库）。
-- =============================================================================

ALTER TABLE users
    ADD COLUMN password_hash VARCHAR(60) NULL COMMENT 'BCrypt 密码哈希（$2a$10$...，固定60字符；NULL=未设置密码）' AFTER role;
