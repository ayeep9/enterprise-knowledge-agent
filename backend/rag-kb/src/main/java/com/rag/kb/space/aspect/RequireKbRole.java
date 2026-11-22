package com.rag.kb.space.aspect;

import com.rag.kb.space.rbac.KbRole;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * ============================================================================
 * 空间 RBAC 校验注解 @RequireKbRole（P19）
 * ----------------------------------------------------------------------------
 * 标注在「按空间/文档/任务操作」的服务或控制器方法上，切面在方法执行前完成：
 *   1. 空间生命周期判定（DELETED 拒、DISABLED 写拒/读按配置）；
 *   2. Nacos 灰度白名单（ai.kb.space.disabled-spaces）判定；
 *   3. 角色矩阵判定（OWNER > ADMIN > EDITOR > READER，不足 403 + 审计 SPACE_DENIED）。
 * 与 P17/P18 的 @RequireKbOwner / @RequireKbDocOwner 共存：旧注解方法由旧切面
 * 内部委派 RBAC（rbac-enabled=true），本切面跳过这些方法避免重复校验。
 * ============================================================================
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RequireKbRole {

    /** 最低角色要求。 */
    KbRole value() default KbRole.READER;

    /** 是否写操作（停用空间时写操作直接拦截）。 */
    boolean write() default true;

    /** 承载 kbId 的参数名（空字符串表示该方法参数里没有 kbId）。 */
    String kbId() default "kbId";

    /** 承载 docId 的参数名（非空时按文档反查 kbId）。 */
    String docId() default "";

    /** 承载任务 ID 的参数名（非空时按任务反查 kbId）。 */
    String taskId() default "";

    /** 承载操作人的参数名（空则取认证上下文）。 */
    String userId() default "";

    /** 操作名（审计/日志，空则取方法名）。 */
    String action() default "";
}
