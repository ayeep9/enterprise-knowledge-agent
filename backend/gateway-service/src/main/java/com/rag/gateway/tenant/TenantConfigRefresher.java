package com.rag.gateway.tenant;

import java.util.List;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.stereotype.Component;

import com.rag.common.tenant.SensitiveMasker;
import com.rag.common.tenant.TenantProperties;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 租户配置热刷新（P30）：Nacos 变更 rag.tenant.* 后重载脱敏自定义正则，无需重启。
 *
 * <p>不直接依赖 {@code TenantProperties} 的重新绑定顺序，改用 Binder 从最新 Environment 读取，
 * 避免与 Spring Cloud ConfigurationPropertiesRebinder 的执行顺序耦合。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TenantConfigRefresher implements ApplicationListener<EnvironmentChangeEvent> {

    private final ConfigurableEnvironment environment;

    /** 租户配置 Bean（Nacos 热刷新时把最新 rag.tenant.* 重新绑定到该实例）。 */
    private final TenantProperties tenantProperties;

    /** 启动时加载一次自定义规则。 */
    @PostConstruct
    public void init() {
        apply("startup");
    }

    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        boolean tenantKeyChanged = event.getKeys().stream().anyMatch(key -> key.startsWith("rag.tenant"));
        if (tenantKeyChanged) {
            apply("refresh");
        }
    }

    private void apply(String source) {
        List<String> patterns = Binder.get(environment)
                .bind("rag.tenant.desensitize.custom-patterns", Bindable.listOf(String.class))
                .orElse(List.of());
        int rules = SensitiveMasker.reloadCustom(patterns);
        // P30：把最新 rag.tenant.* 重新绑定到现有 Bean——Nacos 改 disabled-tenants/quota
        // 后无需重启即对下一个请求生效（EnvironmentChangeEvent 由 Nacos 刷新触发）。
        Binder.get(environment).bind("rag.tenant", Bindable.ofInstance(tenantProperties));
        log.info("[tenant] 脱敏自定义规则加载完成 source={} rules={}", source, rules);
        log.info("[tenant] 租户配置热刷新完成 source={} enabled={} defaultTenant={} desensitizeEnabled={} "
                        + "disabledTenants={} grayscaleTenants={}",
                source, tenantProperties.isEnabled(), tenantProperties.getDefaultTenant(),
                tenantProperties.getDesensitize().isEnabled(),
                tenantProperties.getDesensitize().getDisabledTenants(),
                tenantProperties.getGrayscaleTenants());
    }
}
