package com.rag.gateway.nacos;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * ============================================================================
 * P30 / F3：Nacos 配置审计落库单测
 * ----------------------------------------------------------------------------
 * 验证：一次变更写一条 GLOBAL 范围记录、变更来源按发布通道记录、
 * 审计失败只告警不抛出（不能阻断配置生效）。
 * ============================================================================
 */
class NacosConfigAuditServiceTest {

    @Test
    void recordsChangeWithGlobalScopeAndOperator() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        NacosConfigAuditService service = new NacosConfigAuditService(jdbc);

        service.record("rag-gateway.yaml", "DEFAULT_GROUP", "nacos-listener",
                "rag.slo.enabled", "rag.slo.enabled: true", "rag.slo.enabled: false");

        verify(jdbc).update(contains("INSERT INTO nacos_config_audit"),
                eq("rag-gateway.yaml"), eq("DEFAULT_GROUP"), eq("GLOBAL"), eq("nacos-listener"),
                eq("rag.slo.enabled"), eq("rag.slo.enabled: true"), eq("rag.slo.enabled: false"),
                eq("nacos-config-change"), any(Timestamp.class));
    }

    @Test
    void auditFailureIsSwallowed() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        doThrow(new RuntimeException("db down"))
                .when(jdbc).update(contains("INSERT INTO nacos_config_audit"),
                        any(), any(), any(), any(), any(), any(), any(), any(), any());
        NacosConfigAuditService service = new NacosConfigAuditService(jdbc);

        assertThatCode(() -> service.record("rag-gateway.yaml", "DEFAULT_GROUP", "nacos-listener",
                "a", "old", "new")).doesNotThrowAnyException();
    }
}
