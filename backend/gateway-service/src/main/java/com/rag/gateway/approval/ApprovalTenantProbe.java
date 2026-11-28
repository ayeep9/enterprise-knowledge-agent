package com.rag.gateway.approval;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 审批记录租户探针 ApprovalTenantProbe（P30）
 * ----------------------------------------------------------------------------
 * 为什么需要它：审批表的 Hibernate 查询带 {@code @TenantId} 过滤，跨租户读写会
 * 直接“查不到”而不是报 403。为了让跨租户访问返回明确的 403（而不是伪装成 404），
 * 在进入租户过滤查询前，用一条绕过租户过滤的原生 SQL 只读出租户归属，
 * 由 {@link ApprovalPermissionAspect#assertTenant(String)} 判定。
 *
 * 该查询只 select tenant_id，不返回业务数据；查不到返回 null，交给后续逻辑
 * 走“审批单不存在”的既有分支。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class ApprovalTenantProbe {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 读取审批单归属租户（绕过租户过滤）。
     *
     * @param approvalId 审批单 ID
     * @return 租户 ID；记录不存在返回 null
     */
    public String tenantOf(Long approvalId) {
        if (approvalId == null) {
            return null;
        }
        var rows = jdbcTemplate.queryForList(
                "SELECT tenant_id FROM approvals WHERE approval_id = ?", String.class, approvalId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
