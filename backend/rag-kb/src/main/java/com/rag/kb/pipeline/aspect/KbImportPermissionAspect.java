package com.rag.kb.pipeline.aspect;

import com.rag.common.context.UserContext;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.space.aspect.RequireKbRole;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;

/**
 * ============================================================================
 * 导入权限切面 KbImportPermissionAspect（P17 建立，P19 接入 RBAC）
 * ----------------------------------------------------------------------------
 * 拦截 {@link RequireKbOwner} 标注的方法：
 *   - rbac-enabled=true（P19 默认）→ 委派 {@link KbRbacService#require} 做
 *     生命周期 + 灰度 + 角色矩阵校验，角色取方法上的 @RequireKbRole（缺省 EDITOR）；
 *   - rbac-enabled=false（回滚）→ 走 P17 原 {@link KbSpaceGuard} 单 owner 逻辑。
 * 两种模式都保留「taskId → task.kbId」解析，越权统一 403（KbAccessDeniedException）。
 * 不注册 @Component，由 KbImportConfiguration 以 @Bean 装配（避免双代理）。
 * ============================================================================
 */
@Aspect
public class KbImportPermissionAspect {

    private static final Logger log = LoggerFactory.getLogger(KbImportPermissionAspect.class);

    private final KbSpaceGuard guard;

    private final KbImportTaskRepository taskRepository;

    /** P19：RBAC 服务（旧构造器为 null 时走 P17 逻辑，供单测复用）。 */
    private final KbRbacService rbac;

    /** P19：空间配置（判定 rbac-enabled 开关）。 */
    private final KbSpaceProperties spaceProperties;

    /**
     * P17 构造（保留：单测与 rbac 未装配场景）。
     *
     * @param guard          空间守卫
     * @param taskRepository 任务仓库
     */
    public KbImportPermissionAspect(KbSpaceGuard guard, KbImportTaskRepository taskRepository) {
        this(guard, taskRepository, null, null);
    }

    /**
     * P19 构造：额外注入 RBAC 服务与空间配置。
     *
     * @param guard           空间守卫
     * @param taskRepository  任务仓库
     * @param rbac            RBAC 服务
     * @param spaceProperties 空间配置
     */
    public KbImportPermissionAspect(KbSpaceGuard guard, KbImportTaskRepository taskRepository,
                                    KbRbacService rbac, KbSpaceProperties spaceProperties) {
        this.guard = guard;
        this.taskRepository = taskRepository;
        this.rbac = rbac;
        this.spaceProperties = spaceProperties;
    }

    /**
     * 环绕拦截：先校验归属/角色，再执行目标方法。
     *
     * @param joinPoint 连接点
     * @param required  注解
     * @return 目标方法返回值
     * @throws Throwable 目标方法异常
     */
    @Around("@annotation(required)")
    public Object around(ProceedingJoinPoint joinPoint, RequireKbOwner required) throws Throwable {
        String user = UserContext.currentUserId();
        String target = required.value();
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        String[] names = ((MethodSignature) joinPoint.getSignature()).getParameterNames();
        Object[] args = joinPoint.getArgs();
        String kbId = null;
        Long taskId = null;
        String traceId = null;
        if (names != null) {
            for (int i = 0; i < names.length; i++) {
                if (!target.equals(names[i])) {
                    continue;
                }
                Object value = args[i];
                if (value instanceof String s) {
                    kbId = s;
                } else if (value instanceof Long l) {
                    taskId = l;
                }
            }
        }
        KbImportTaskEntity task = null;
        if (taskId != null) {
            final Long tid = taskId;
            task = taskRepository.findById(tid)
                    .orElseThrow(() -> new com.rag.common.BizException(
                            com.rag.common.ErrorCode.DOC_NOT_FOUND, "导入任务不存在: taskId=" + tid));
            kbId = task.getKbId();
            traceId = task.getTraceId();
        }
        boolean rbacOn = rbac != null && spaceProperties != null && spaceProperties.isRbacEnabled();
        if (rbacOn) {
            KbRole required2 = method.getAnnotation(RequireKbRole.class) == null
                    ? KbRole.EDITOR : method.getAnnotation(RequireKbRole.class).value();
            rbac.require(kbId, user, required2, true, "导入:" + method.getName(), traceId);
        } else if (task != null) {
            guard.ensureTaskOwner(task.getOwnerId(), user, traceId, taskId, kbId);
        } else {
            guard.ensureAccess(kbId, user, null);
        }
        log.debug("[KbImport] 权限校验通过 user={} kbId={} taskId={} rbac={}", user, kbId, taskId, rbacOn);
        return joinPoint.proceed();
    }
}
