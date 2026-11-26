package com.rag.common.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 租户配置绑定单测（P30 门禁⑥）：灰度列表、脱敏按租户开关、默认配额。
 */
class TenantPropertiesTest {

    @Test
    @DisplayName("灰度列表为空时所有租户生效")
    void emptyGrayscaleMeansAll() {
        TenantProperties properties = new TenantProperties();
        assertThat(properties.isGrayscale("tenant-a")).isTrue();
        assertThat(properties.isGrayscale("tenant-b")).isTrue();
    }

    @Test
    @DisplayName("灰度列表非空时仅列表内租户生效")
    void grayscaleRestricts() {
        TenantProperties properties = new TenantProperties();
        properties.setGrayscaleTenants(List.of("tenant-b"));
        assertThat(properties.isGrayscale("tenant-b")).isTrue();
        assertThat(properties.isGrayscale("tenant-a")).isFalse();
    }

    @Test
    @DisplayName("脱敏全局开关与按租户关闭")
    void desensitizeSwitches() {
        TenantProperties properties = new TenantProperties();
        assertThat(properties.isDesensitizeEnabled("tenant-a")).isTrue();

        properties.getDesensitize().setDisabledTenants(List.of("tenant-b"));
        assertThat(properties.isDesensitizeEnabled("tenant-b")).isFalse();
        assertThat(properties.isDesensitizeEnabled("tenant-a")).isTrue();

        properties.getDesensitize().setEnabled(false);
        assertThat(properties.isDesensitizeEnabled("tenant-a")).isFalse();
    }

    @Test
    @DisplayName("默认配额阈值与告警比例")
    void defaultQuota() {
        TenantProperties properties = new TenantProperties();
        assertThat(properties.isEnabled()).isTrue();
        assertThat(properties.getDefaultTenant()).isEqualTo(TenantContext.DEFAULT_TENANT);
        assertThat(properties.getQuota().getDocLimit()).isEqualTo(1000L);
        assertThat(properties.getQuota().getChunkLimit()).isEqualTo(100000L);
        assertThat(properties.getQuota().getSessionLimit()).isEqualTo(10000L);
        assertThat(properties.getQuota().getExportDailyLimit()).isEqualTo(200L);
        assertThat(properties.getQuota().getModelDailyLimit()).isEqualTo(100000L);
        assertThat(properties.getQuota().getAlertRatio()).isEqualTo(0.8d);
    }
}
