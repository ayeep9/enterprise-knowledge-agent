package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.rag.common.BizException;
import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;

/**
 * 请求优先级解析单测（P31 门禁④）：平台运维 0 > 租户管理员 1 > 普通用户 2，角色缓存与权限校验。
 */
class SloPriorityServiceTest {

    private UserRepository userRepository;

    private SloPriorityService service;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        service = new SloPriorityService(userRepository);
    }

    @Test
    @DisplayName("平台超管/租户管理员/普通成员/不存在用户映射为 0/1/2/2")
    void resolvePriorities() {
        when(userRepository.findAnyTenantById("root")).thenReturn(Optional.of(user("PLATFORM_ADMIN")));
        when(userRepository.findAnyTenantById("admin")).thenReturn(Optional.of(user("TENANT_ADMIN")));
        when(userRepository.findAnyTenantById("alice")).thenReturn(Optional.of(user("MEMBER")));
        when(userRepository.findAnyTenantById("ghost")).thenReturn(Optional.empty());

        assertThat(service.resolve("root")).isZero();
        assertThat(service.resolve("admin")).isEqualTo(1);
        assertThat(service.resolve("alice")).isEqualTo(2);
        assertThat(service.resolve("ghost")).isEqualTo(2);
        assertThat(service.resolve(null)).isEqualTo(2);
    }

    @Test
    @DisplayName("角色查询走本地缓存，evict 后重新查库")
    void roleCached() {
        when(userRepository.findAnyTenantById("root")).thenReturn(Optional.of(user("PLATFORM_ADMIN")));
        service.resolve("root");
        service.resolve("root");
        verify(userRepository, times(1)).findAnyTenantById("root");
        service.evict("root");
        service.resolve("root");
        verify(userRepository, times(2)).findAnyTenantById("root");
    }

    @Test
    @DisplayName("非平台超管回放被 1009 拒绝，平台超管放行")
    void requirePlatformAdmin() {
        when(userRepository.findAnyTenantById("admin")).thenReturn(Optional.of(user("TENANT_ADMIN")));
        when(userRepository.findAnyTenantById("root")).thenReturn(Optional.of(user("PLATFORM_ADMIN")));

        assertThatThrownBy(() -> service.requirePlatformAdmin("admin"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("平台超级管理员");
        service.requirePlatformAdmin("root");
        assertThat(service.isAdmin("admin")).isTrue();
        assertThat(service.isPlatformAdmin("root")).isTrue();
    }

    private static UserEntity user(String tenantRole) {
        UserEntity entity = new UserEntity();
        entity.setUserId("u-" + tenantRole);
        entity.setTenantRole(tenantRole);
        return entity;
    }
}