package com.rag.gateway.approval;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.tenant.TenantContext;
import com.rag.gateway.slo.SloPriorityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 审批 RBAC 切面 ApprovalPermissionAspect（P30）
 * ----------------------------------------------------------------------------
 * 在审批写操作（approve/reject/callback）进入业务前校验角色：
 *   - 平台管理员 / 租户管理员可审批；
 *   - 普通成员审批一律 TENANT_FORBIDDEN（HTTP 403）。
 * 开关：rag.approval.rbac.enabled=false 时旁路（兼容旧行为）。
 *
 * 说明：审批单归属校验（跨租户/非本人）在控制器内按记录逐条校验，
 * 因为需要先加载审批单才能拿到 tenantId / requesterId。
 * ============================================================================
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class ApprovalPermissionAspect {

    /** 角色服务（复用 SLO 优先级解析，5 分钟缓存）。 */
    private final SloPriorityService roles;

    /** RBAC 开关。 */
    private final ApprovalProperties properties;

    /**
     * 方法执行前校验角色。
     *
     * @param joinPoint 切点
     * @param permission 注解
     */
    @Before("@annotation(permission)")
    public void check(JoinPoint joinPoint, ApprovalPermission permission) {
        if (!properties.isRbacEnabled()) {
            return;
        }
        String userId = UserContext.currentUserId();
        boolean admin = roles.isAdmin(userId);
        if (permission.value() == ApprovalPermission.Mode.ADMIN && !admin) {
            log.warn("[ApprovalRBAC] 非管理员尝试审批操作 user={} method={}", userId,
                    joinPoint.getSignature().toShortString());
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, "仅管理员可执行审批操作");
        }
        if (permission.value() == ApprovalPermission.Mode.REQUESTER) {
            // 申请人校验需要审批单 ID，交给控制器内逐条校验；此处仅兜底要求已登录
            if (userId == null || userId.isBlank()) {
                throw new BizException(ErrorCode.UNAUTHORIZED, "未登录");
            }
        }
    }

    /**
     * 仅校验租户归属：用于租户过滤查询之前（此时还拿不到申请人）。
     *
     * @param recordTenant 审批单租户；null 表示记录不存在，交由后续分支处理
     */
    public void assertTenant(String recordTenant) {
        if (!properties.isRbacEnabled()) {
            return;
        }
        String currentTenant = TenantContext.currentTenant();
        if (recordTenant != null && !recordTenant.isBlank() && !recordTenant.equals(currentTenant)) {
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, "无权访问其他租户的审批记录");
        }
    }

    /**
     * 校验审批记录归属租户与开关状态（跨租户 403）。
     *
     * @param recordTenant 审批单租户
     * @param recordRequester 申请人
     * @param mode 权限模式
     */
    public void assertRecordAccess(String recordTenant, String recordRequester, ApprovalPermission.Mode mode) {
        if (!properties.isRbacEnabled()) {
            return;
        }
        String currentTenant = TenantContext.currentTenant();
        if (recordTenant != null && !recordTenant.isBlank() && !recordTenant.equals(currentTenant)) {
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, "无权访问其他租户的审批记录");
        }
        String userId = UserContext.currentUserId();
        if (mode == ApprovalPermission.Mode.REQUESTER
                && !roles.isAdmin(userId)
                && !userId.equals(recordRequester)) {
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, "仅申请人本人或管理员可操作该审批单");
        }
    }
}
