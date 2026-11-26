package com.rag.common.tenant;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;

/**
 * 租户数据守卫（P30）：显式跨租户访问拦截，与 Hibernate {@code @TenantId} 自动条件互补。
 *
 * <p>自动条件防“漏写 SQL”，本守卫防“显式传入他人 tenantId / 资源 ID”的越权请求，
 * 命中后累计 {@code rag_tenant_cross_tenant_block_total{source,target}} 并返回 1009。</p>
 */
@Component
@RequiredArgsConstructor
public class TenantGuard {

    private static volatile TenantGuard instance;

    private final JdbcTemplate jdbcTemplate;
    private final MeterRegistry meterRegistry;

    /**
     * 静态入口（供 rag-kb / agent-service 等无网关注入点的服务调用）。
     *
     * @return 实例；单元测试无 Spring 上下文时为 null
     */
    public static TenantGuard get() {
        return instance;
    }

    @PostConstruct
    void register() {
        instance = this;
    }

    /**
     * 校验知识库归属当前租户。
     *
     * @param kbId 知识库 ID
     */
    public void checkKb(String kbId) {
        check("kb_space", "kb_id", kbId, "kb");
    }

    /**
     * 校验会话归属当前租户。
     *
     * @param sessionId 会话 ID
     */
    public void checkSession(Long sessionId) {
        check("sessions", "session_id", sessionId, "session");
    }

    /**
     * 校验文档归属当前租户。
     *
     * @param docId 文档 ID
     */
    public void checkDoc(Long docId) {
        check("documents", "doc_id", docId, "doc");
    }

    /**
     * 校验请求显式携带的 tenantId。
     *
     * @param requested 请求租户
     */
    public void checkTenantId(String requested) {
        if (!TenantContext.isEnabled() || requested == null || requested.isBlank()) {
            return;
        }
        String current = TenantContext.currentTenant();
        if (!current.equals(requested.trim())) {
            blocked(current, requested.trim());
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, "tenant=" + requested);
        }
    }

    private void check(String table, String column, Object value, String source) {
        if (!TenantContext.isEnabled() || value == null) {
            return;
        }
        String current = TenantContext.currentTenant();
        List<String> owners = jdbcTemplate.queryForList(
                "SELECT tenant_id FROM " + table + " WHERE " + column + " = ?", String.class, value);
        if (owners.isEmpty()) {
            return;
        }
        String owner = owners.get(0);
        if (owner != null && !owner.equals(current)) {
            blocked(current, owner);
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, source + "=" + value);
        }
    }

    private void blocked(String source, String target) {
        Counter.builder("rag.tenant.cross_tenant_block")
                .tag("source", source).tag("target", target).register(meterRegistry).increment();
    }
}