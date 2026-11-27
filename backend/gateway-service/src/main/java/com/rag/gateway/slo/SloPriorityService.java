package com.rag.gateway.slo;

import java.time.Duration;

import org.springframework.stereotype.Component;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;

import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * 优先级解析 SloPriorityService（P31 门禁④）
 * ----------------------------------------------------------------------------
 * 平台运维 0 > 租户管理员 1 > 普通用户 2（数字越小越优先）。
 * 角色来自 users.tenant_role（P30），5 分钟本地缓存避免每请求查库。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class SloPriorityService {

    /** 平台超级管理员。 */
    public static final String PLATFORM_ADMIN = "PLATFORM_ADMIN";

    /** 租户管理员。 */
    public static final String TENANT_ADMIN = "TENANT_ADMIN";

    /** 普通成员。 */
    public static final String MEMBER = "MEMBER";

    private final UserRepository userRepository;

    private final Cache<String, String> roleCache = Caffeine.newBuilder()
            .maximumSize(10_000).expireAfterWrite(Duration.ofMinutes(5)).build();

    /**
     * 解析优先级。
     *
     * @param userId 用户
     * @return 0/1/2
     */
    public int resolve(String userId) {
        String role = roleOf(userId);
        return switch (role) {
            case PLATFORM_ADMIN -> 0;
            case TENANT_ADMIN -> 1;
            default -> 2;
        };
    }

    /** 角色（带缓存，查不到按 MEMBER）。 */
    public String roleOf(String userId) {
        if (userId == null || userId.isBlank()) {
            return MEMBER;
        }
        return roleCache.get(userId, id -> userRepository.findAnyTenantById(id)
                .map(UserEntity::getTenantRole)
                .filter(r -> r != null && !r.isBlank())
                .orElse(MEMBER));
    }

    /** 是否管理员（平台或租户）。 */
    public boolean isAdmin(String userId) {
        String role = roleOf(userId);
        return PLATFORM_ADMIN.equals(role) || TENANT_ADMIN.equals(role);
    }

    /** 是否平台超级管理员。 */
    public boolean isPlatformAdmin(String userId) {
        return PLATFORM_ADMIN.equals(roleOf(userId));
    }

    /** 要求平台超级管理员，否则 1009（403）。 */
    public void requirePlatformAdmin(String userId) {
        if (!isPlatformAdmin(userId)) {
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, "需要平台超级管理员");
        }
    }

    /** 清缓存（测试/角色变更后）。 */
    public void evict(String userId) {
        roleCache.invalidate(userId);
    }
}
