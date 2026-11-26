package com.rag.common.tenant;

import org.hibernate.context.spi.CurrentTenantIdentifierResolver;

/**
 * Hibernate 6 租户解析器（P30）：给 {@code @TenantId} 提供当前租户，
 * 等价于原方案中 MyBatis 拦截器自动追加 tenant_id 条件。
 */
public class TenantIdentifierResolver implements CurrentTenantIdentifierResolver<String> {

    @Override
    public String resolveCurrentTenantIdentifier() {
        // 软回滚（P30 回滚方案 1）：rag.tenant.enabled=false 或租户未灰度时，
        // 统一按默认租户读写，等价于 P30 之前的单租户行为，业务数据仍在 tenant-default 下。
        return TenantContext.isEnabled() ? TenantContext.currentTenant() : TenantContext.DEFAULT_TENANT;
    }

    @Override
    public boolean validateExistingCurrentSessions() {
        return true;
    }
}