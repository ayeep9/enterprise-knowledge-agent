package com.rag.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.mock.env.MockEnvironment;

import com.rag.common.tenant.SensitiveMasker;
import com.rag.common.tenant.TenantProperties;

/**
 * 租户配置热刷新单测（P30 门禁⑥）：Nacos 变更自定义脱敏正则无需重启即生效。
 */
class TenantConfigRefresherTest {

    @AfterEach
    void tearDown() {
        SensitiveMasker.reloadCustom(java.util.List.of());
    }

    @Test
    @DisplayName("启动加载与事件刷新均按最新 Environment 重建规则")
    void reloadsRulesOnEnvironmentChange() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("rag.tenant.desensitize.custom-patterns[0]", "EMP-\\d{4}");
        TenantProperties props = new TenantProperties();
        TenantConfigRefresher refresher = new TenantConfigRefresher(env, props);

        refresher.init();
        assertThat(SensitiveMasker.customRuleCount()).isEqualTo(1);
        assertThat(SensitiveMasker.mask("工号 EMP-1234")).isEqualTo("工号 ***");

        env.setProperty("rag.tenant.desensitize.custom-patterns[0]", "CASE-[A-Z]{2}");
        env.setProperty("rag.tenant.desensitize.disabled-tenants[0]", "tenant-default");
        refresher.onApplicationEvent(new EnvironmentChangeEvent(
                Set.of("rag.tenant.desensitize.custom-patterns[0]")));

        // P30 门禁⑥：按租户开关也随 Nacos 热刷新，无需重启
        assertThat(props.getDesensitize().getDisabledTenants()).containsExactly("tenant-default");
        assertThat(props.isDesensitizeEnabled("tenant-default")).isFalse();
        assertThat(SensitiveMasker.customRuleCount()).isEqualTo(1);
        assertThat(SensitiveMasker.mask("案例 CASE-AB")).isEqualTo("案例 ***");
        assertThat(SensitiveMasker.mask("工号 EMP-1234")).isEqualTo("工号 EMP-1234");
    }

    @Test
    @DisplayName("无关配置变更不触碰规则")
    void ignoresUnrelatedKeys() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("rag.tenant.desensitize.custom-patterns[0]", "EMP-\\d{4}");
        TenantConfigRefresher refresher = new TenantConfigRefresher(env, new TenantProperties());
        refresher.init();

        refresher.onApplicationEvent(new EnvironmentChangeEvent(Set.of("rag.model.route.enabled")));
        assertThat(SensitiveMasker.customRuleCount()).isEqualTo(1);
    }
}
