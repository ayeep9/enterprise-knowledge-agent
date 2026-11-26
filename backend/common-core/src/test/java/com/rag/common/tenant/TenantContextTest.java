package com.rag.common.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 租户上下文单测（P30）：默认租户、设置/清理、软回滚开关、runAs 还原。
 */
class TenantContextTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("未设置上下文时回退默认租户且开关为开")
    void defaultsToDefaultTenant() {
        assertThat(TenantContext.currentTenant()).isEqualTo(TenantContext.DEFAULT_TENANT);
        assertThat(TenantContext.currentTenantOrNull()).isNull();
        assertThat(TenantContext.isEnabled()).isTrue();
        assertThat(TenantContext.isDesensitizeEnabled()).isTrue();
    }

    @Test
    @DisplayName("set 写入租户与开关，clear 后彻底清空")
    void setAndClear() {
        TenantContext.set("tenant-b", false, false);
        assertThat(TenantContext.currentTenant()).isEqualTo("tenant-b");
        assertThat(TenantContext.isEnabled()).isFalse();
        assertThat(TenantContext.isDesensitizeEnabled()).isFalse();

        TenantContext.clear();
        assertThat(TenantContext.currentTenant()).isEqualTo(TenantContext.DEFAULT_TENANT);
        assertThat(TenantContext.currentTenantOrNull()).isNull();
    }

    @Test
    @DisplayName("空白租户回退默认租户")
    void blankFallsBack() {
        TenantContext.set("  ", true, true);
        assertThat(TenantContext.currentTenant()).isEqualTo(TenantContext.DEFAULT_TENANT);
    }

    @Test
    @DisplayName("runAs 执行后恢复原租户")
    void runAsRestores() {
        TenantContext.set("tenant-a", true, true);
        String inner = TenantContext.runAs("tenant-b", TenantContext::currentTenant);
        assertThat(inner).isEqualTo("tenant-b");
        assertThat(TenantContext.currentTenant()).isEqualTo("tenant-a");
    }

    @Test
    @DisplayName("runAs 异常时同样恢复")
    void runAsRestoresOnFailure() {
        TenantContext.set("tenant-a", true, true);
        try {
            TenantContext.runAs("tenant-b", () -> {
                throw new IllegalStateException("boom");
            });
        } catch (IllegalStateException ignored) {
            // 期望抛错，仅验证上下文恢复
        }
        assertThat(TenantContext.currentTenant()).isEqualTo("tenant-a");
    }
}
