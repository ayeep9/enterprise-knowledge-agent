package com.rag.gateway.approval;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * ============================================================================
 * 审批权限注解 ApprovalPermission（P30 RBAC 切面入口）
 * ----------------------------------------------------------------------------
 * 标注在审批控制器方法上，由 {@link ApprovalPermissionAspect} 在调用前校验：
 *   ADMIN      ：仅平台管理员 / 租户管理员（users.tenant_role）
 *   REQUESTER  ：申请人本人或管理员
 * 越权统一抛 TENANT_FORBIDDEN（HTTP 403）。
 * ============================================================================
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ApprovalPermission {

    /** 需要的权限模式。 */
    Mode value() default Mode.ADMIN;

    /** 权限模式。 */
    enum Mode {
        /** 审批人：管理员。 */
        ADMIN,
        /** 申请人本人或管理员。 */
        REQUESTER
    }
}
