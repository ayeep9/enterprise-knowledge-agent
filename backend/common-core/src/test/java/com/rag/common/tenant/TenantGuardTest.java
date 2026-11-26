package com.rag.common.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 跨租户访问守卫单测（P30 门禁①）：显式 ID 越权拦截、指标累计、开关回退。
 */
class TenantGuardTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("访问其他租户知识库返回 1009 并累计拦截指标")
    void blocksOtherTenantKb() {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.rows.put("kb_space", List.of("tenant-b"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TenantGuard guard = new TenantGuard(jdbc, registry);
        TenantContext.set("tenant-a", true, true);

        assertThatThrownBy(() -> guard.checkKb("kb-1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.TENANT_FORBIDDEN);
        assertThat(registry.get("rag.tenant.cross_tenant_block")
                .tag("source", "tenant-a").tag("target", "tenant-b").counter().count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("同租户资源放行")
    void allowsSameTenant() {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.rows.put("sessions", List.of("tenant-a"));
        TenantGuard guard = new TenantGuard(jdbc, new SimpleMeterRegistry());
        TenantContext.set("tenant-a", true, true);

        guard.checkSession(99L);
    }

    @Test
    @DisplayName("隔离开关闭后不做显式拦截（软回滚）")
    void skipsWhenDisabled() {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.rows.put("documents", List.of("tenant-b"));
        TenantGuard guard = new TenantGuard(jdbc, new SimpleMeterRegistry());
        TenantContext.set("tenant-a", false, true);

        guard.checkDoc(1L);
    }

    @Test
    @DisplayName("请求显式携带他人 tenantId 返回 1009")
    void blocksForeignTenantId() {
        TenantGuard guard = new TenantGuard(new FakeJdbc(), new SimpleMeterRegistry());
        TenantContext.set("tenant-a", true, true);

        assertThatThrownBy(() -> guard.checkTenantId("tenant-b"))
                .isInstanceOf(BizException.class);
        guard.checkTenantId("tenant-a");
    }

    /** 只读假 JdbcTemplate：按 SQL 关键字返回租户列。 */
    static class FakeJdbc extends JdbcTemplate {

        final Map<String, List<String>> rows = new LinkedHashMap<>();

        @Override
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            for (Map.Entry<String, List<String>> entry : rows.entrySet()) {
                if (sql.contains(entry.getKey())) {
                    return entry.getValue().stream().map(elementType::cast).toList();
                }
            }
            return List.of();
        }
    }
}
