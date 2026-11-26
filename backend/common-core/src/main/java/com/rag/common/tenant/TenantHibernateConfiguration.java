package com.rag.common.tenant;

import org.hibernate.cfg.AvailableSettings;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Hibernate 多租户配置（P30）：把 {@link TenantIdentifierResolver} 注册给 Hibernate，
 * 使所有带 {@code @TenantId} 的实体自动按 tenant_id 过滤/回填。
 */
@Configuration
public class TenantHibernateConfiguration {

    /**
     * 注册租户解析器。
     *
     * @return Hibernate 属性定制器
     */
    @Bean
    public HibernatePropertiesCustomizer tenantHibernatePropertiesCustomizer() {
        return properties -> properties.put(AvailableSettings.MULTI_TENANT_IDENTIFIER_RESOLVER,
                new TenantIdentifierResolver());
    }
}