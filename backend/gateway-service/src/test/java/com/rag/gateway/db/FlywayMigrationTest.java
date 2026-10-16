package com.rag.gateway.db;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2 项5：Flyway 迁移脚本资源断言测试。
 * ----------------------------------------------------------------------------
 * 说明：不真正连库跑 Flyway（避免 Testcontainers 依赖与 MySQL 容器），
 * 改为对 classpath 上的迁移脚本做存在性 + 关键语句断言：
 *   - V1 必须包含 init.sql 的 8 张表 + alice/bob 种子（与独立初始化脚本语义一致）；
 *   - V1 不得包含 CREATE DATABASE / USE（Flyway 已连库）；
 *   - V2 必须给 approvals 补异步执行状态列。
 * 真实「既有库 baseline / 全新库从零建表」由运行时验证记录在 docs/prod-p2.md。
 */
class FlywayMigrationTest {

    /**
     * 从 classpath 读取迁移脚本全文。
     *
     * @param name 脚本相对 db/migration 的路径
     * @return 文件文本
     */
    private String read(String name) {
        try (InputStream in = getClass().getResourceAsStream("/db/migration/" + name)) {
            assertNotNull(in, "迁移脚本缺失: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("读取迁移脚本失败: " + name, e);
        }
    }

    @Test
    void v1_containsAllEightTables_andSeeds() {
        String v1 = read("V1__init.sql");
        // 8 张表逐一断言（与 init.sql 对齐）
        for (String table : new String[]{
                "users", "documents", "doc_permission", "sessions",
                "chat_messages", "approvals", "bad_cases", "tool_records"}) {
            assertTrue(v1.contains("CREATE TABLE IF NOT EXISTS " + table),
                    "V1 缺少表: " + table);
        }
        // 种子幂等
        assertTrue(v1.contains("INSERT IGNORE INTO users"), "V1 缺少幂等种子");
        assertTrue(v1.contains("'alice'") && v1.contains("'bob'"), "V1 缺少 alice/bob 种子");
    }

    @Test
    void v1_hasNoCreateDatabaseOrUse() {
        String v1 = read("V1__init.sql");
        // 先剥离 SQL 注释（-- 行），只对可执行语句做断言，避免注释里提到关键字误判
        String executable = v1.replaceAll("--[^\\n]*", "");
        // Flyway 通过 datasource 连库，脚本不得自己建库/切库
        assertFalse(executable.toUpperCase().contains("CREATE DATABASE"),
                "V1 不应包含 CREATE DATABASE（Flyway 已连库）");
        assertFalse(executable.toUpperCase().matches("(?s).*\\bUSE\\s+rag_agent\\b.*"),
                "V1 不应包含 USE rag_agent");
    }

    @Test
    void v2_addsApprovalAsyncColumns() {
        String v2 = read("V2__approval_async_execution.sql");
        assertTrue(v2.contains("ALTER TABLE approvals"), "V2 应对 approvals 加列");
        for (String col : new String[]{"execution_state", "final_answer", "error_message", "error_code"}) {
            assertTrue(v2.contains(col), "V2 缺少列: " + col);
        }
    }

    /**
     * P3 项9：V3 必须给 documents 加软删三列、建 recycle_outbox 发件箱表。
     */
    @Test
    void v3_addsSoftDeleteColumns_andOutboxTable() {
        String v3 = read("V3__recycle_outbox.sql");
        assertTrue(v3.contains("ALTER TABLE documents"), "V3 应对 documents 加软删列");
        for (String col : new String[]{"deleted_at", "deleted_by", "deleted_reason"}) {
            assertTrue(v3.contains(col), "V3 缺少软删列: " + col);
        }
        assertTrue(v3.contains("CREATE TABLE IF NOT EXISTS recycle_outbox"), "V3 应建 recycle_outbox 表");
        for (String col : new String[]{"doc_id", "operation", "state", "error_msg", "attempts"}) {
            assertTrue(v3.contains(col), "V3 recycle_outbox 缺少列: " + col);
        }
    }

    /**
     * R2 阶段B-B1：V4 必须给 users 加 password_hash 列（BCrypt 哈希，60 字符，可空）。
     */
    @Test
    void v4_addsUsersPasswordHashColumn() {
        String v4 = read("V4__users_password_hash.sql");
        assertTrue(v4.contains("ALTER TABLE users"), "V4 应对 users 加列");
        assertTrue(v4.contains("password_hash"), "V4 缺少 password_hash 列");
        assertTrue(v4.toUpperCase().contains("VARCHAR(60)"), "password_hash 应为 VARCHAR(60)（BCrypt 输出定长 60）");
    }
}
