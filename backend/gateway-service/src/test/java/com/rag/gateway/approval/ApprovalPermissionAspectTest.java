package com.rag.gateway.approval;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.tenant.TenantContext;
import com.rag.gateway.slo.SloPriorityService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ============================================================================
 * P30 / F1：审批 RBAC 切面单测
 * ----------------------------------------------------------------------------
 * 验收点：跨租户访问 403；非本人（非管理员）操作他人审批单 403；
 * 管理员放行；开关关闭时完全旁路。
 * ============================================================================
 */
class ApprovalPermissionAspectTest {

    private SloPriorityService roles;

    private ApprovalProperties properties;

    private ApprovalPermissionAspect aspect;

    @BeforeEach
    void setUp() {
        roles = mock(SloPriorityService.class);
        properties = new ApprovalProperties();
        aspect = new ApprovalPermissionAspect(roles, properties);
        TenantContext.set("tenant-a", true, false);
        UserContext.set("alice");
        when(roles.isAdmin("alice")).thenReturn(false);
        when(roles.isAdmin("admin")).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        UserContext.clear();
    }

    @Test
    void rejectsCrossTenantAccess() {
        assertThatThrownBy(() -> aspect.assertRecordAccess("tenant-b", "alice",
                ApprovalPermission.Mode.REQUESTER))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> org.assertj.core.api.Assertions
                        .assertThat(((BizException) ex).getErrorCode()).isEqualTo(ErrorCode.TENANT_FORBIDDEN))
                .hasMessageContaining("其他租户");
    }

    @Test
    void rejectsNonRequesterMember() {
        assertThatThrownBy(() -> aspect.assertRecordAccess("tenant-a", "bob",
                ApprovalPermission.Mode.REQUESTER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("申请人本人");
    }

    @Test
    void allowsRequesterAndAdminOnSameTenant() {
        assertThatCode(() -> aspect.assertRecordAccess("tenant-a", "alice",
                ApprovalPermission.Mode.REQUESTER)).doesNotThrowAnyException();

        UserContext.set("admin");
        assertThatCode(() -> aspect.assertRecordAccess("tenant-a", "alice",
                ApprovalPermission.Mode.REQUESTER)).doesNotThrowAnyException();
    }

    @Test
    void bypassesAllChecksWhenRbacDisabled() {
        properties.setRbacEnabled(false);
        assertThatCode(() -> aspect.assertRecordAccess("tenant-b", "bob",
                ApprovalPermission.Mode.REQUESTER)).doesNotThrowAnyException();
        assertThatCode(() -> aspect.assertTenant("tenant-b")).doesNotThrowAnyException();
    }

    @Test
    void assertTenantRejectsCrossTenantAndAllowsOwnerOrMissing() {
        assertThatThrownBy(() -> aspect.assertTenant("tenant-b"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> org.assertj.core.api.Assertions
                        .assertThat(((BizException) ex).getErrorCode()).isEqualTo(ErrorCode.TENANT_FORBIDDEN));

        assertThatCode(() -> aspect.assertTenant("tenant-a")).doesNotThrowAnyException();
        // 记录不存在（null）不在这里拦截，交给业务层报“审批单不存在”
        assertThatCode(() -> aspect.assertTenant(null)).doesNotThrowAnyException();
    }
}
