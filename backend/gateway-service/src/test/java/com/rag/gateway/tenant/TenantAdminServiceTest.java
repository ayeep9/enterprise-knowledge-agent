package com.rag.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantProperties;

/**
 * 租户管理/全局审计单测（P30 门禁④）：平台超管 vs 租户管理员可见范围、审计导出 SQL、租户保存。
 */
class TenantAdminServiceTest {

    private FakeJdbc jdbc;
    private TenantQuotaService quotaService;
    private TenantAdminService service;

    @BeforeEach
    void setUp() {
        jdbc = new FakeJdbc();
        jdbc.roles.put("alice", "PLATFORM_ADMIN");
        jdbc.tenants.put("alice", "tenant-default");
        jdbc.roles.put("carol", "TENANT_ADMIN");
        jdbc.tenants.put("carol", "tenant-b");
        jdbc.roles.put("bob", "MEMBER");
        jdbc.tenants.put("bob", "tenant-default");
        quotaService = new TenantQuotaService(jdbc, new TenantProperties(),
                new TenantMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                null, null);
        service = new TenantAdminService(jdbc, new TenantProperties(), quotaService);
        TenantContext.set("tenant-default", true, true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("平台超管通过校验，普通成员被拒")
    void requirePlatformAdmin() {
        service.requirePlatformAdmin("alice");
        assertThatThrownBy(() -> service.requirePlatformAdmin("bob"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.TENANT_FORBIDDEN);
    }

    @Test
    @DisplayName("平台超管不指定租户时返回全租户范围")
    void platformAdminSeesAll() {
        assertThat(service.resolveAuditScope("alice", null)).isNull();
        assertThat(service.resolveAuditScope("alice", "tenant-b")).isEqualTo("tenant-b");
    }

    @Test
    @DisplayName("租户管理员默认只能看本租户，指定他人被拒")
    void tenantAdminScopedToOwn() {
        assertThat(service.resolveAuditScope("carol", null)).isEqualTo("tenant-b");
        assertThat(service.resolveAuditScope("carol", "tenant-b")).isEqualTo("tenant-b");
        assertThatThrownBy(() -> service.resolveAuditScope("carol", "tenant-default"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("普通成员无审计总览权限")
    void memberForbidden() {
        assertThatThrownBy(() -> service.resolveAuditScope("bob", null))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("新租户保存走 INSERT，已有租户走 UPDATE")
    void saveInsertsOrUpdates() {
        jdbc.existing.add(1L);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenantId", "tenant-c");
        body.put("name", "租户C");
        body.put("docLimit", 50);
        service.save(body);
        assertThat(jdbc.updateSql).startsWith("UPDATE rag_tenant");

        jdbc.existing.clear();
        service.save(body);
        assertThat(jdbc.updateSql).startsWith("INSERT INTO rag_tenant");
    }

    @Test
    @DisplayName("全局审计 SQL 含四类事件且挖掘段使用 feedback_operator")
    void auditUnionUsesFeedbackOperator() {
        service.audit(null, null, null, 50);

        assertThat(jdbc.lastQuery).contains("'TOOL_CALL'", "'MODEL_ROUTE'", "'MINING'", "'REINDEX'");
        assertThat(jdbc.lastQuery).contains("feedback_operator AS actor");
        assertThat(jdbc.lastQuery).contains("ORDER BY event_time DESC LIMIT ?");
    }

    @Test
    @DisplayName("按租户与时间范围过滤审计")
    void auditAppliesFilters() {
        jdbc.argsSnapshot = new ArrayList<>();
        service.audit("tenant-b", java.time.LocalDateTime.now().minusDays(1),
                java.time.LocalDateTime.now(), 20);

        assertThat(jdbc.lastQuery).contains("AND tenant_id = ?", "AND event_time >= ?", "AND event_time <= ?");
    }

    /** 假 JdbcTemplate：按 SQL 关键字返回角色/租户/租户行，并记录最后一条 SQL。 */
    static class FakeJdbc extends JdbcTemplate {

        final Map<String, String> roles = new LinkedHashMap<>();
        final Map<String, String> tenants = new LinkedHashMap<>();
        final List<Long> existing = new ArrayList<>();
        String updateSql;
        String lastQuery;
        List<Object> argsSnapshot = new ArrayList<>();

        @Override
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            lastQuery = sql;
            if (sql.contains("tenant_role FROM users")) {
                return List.of(elementType.cast(roles.getOrDefault(String.valueOf(args[0]), "MEMBER")));
            }
            if (sql.contains("tenant_id FROM users")) {
                return List.of(elementType.cast(tenants.getOrDefault(String.valueOf(args[0]),
                        TenantContext.DEFAULT_TENANT)));
            }
            if (sql.contains("SELECT id FROM rag_tenant")) {
                return existing.stream().map(elementType::cast).toList();
            }
            if (sql.contains("FROM rag_tenant ORDER BY tenant_id")) {
                return List.of();
            }
            return List.of();
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            lastQuery = sql;
            argsSnapshot = new ArrayList<>(List.of(args));
            return List.of();
        }

        @Override
        public int update(String sql, Object... args) {
            updateSql = sql;
            return 1;
        }

        @Override
        public Map<String, Object> queryForMap(String sql, Object... args) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tenant_id", String.valueOf(args[0]));
            return row;
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            return requiredType == Long.class ? requiredType.cast(0L) : null;
        }
    }
}
