package com.rag.kb.pipeline.aspect;

import com.rag.common.context.UserContext;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.repository.KbImportTaskRepository;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ============================================================================
 * 导入权限切面 KbImportPermissionAspect（P17）
 * ----------------------------------------------------------------------------
 * 拦截 {@link RequireKbOwner} 标注的方法：按参数名取出 kbId 或 taskId，
 * 交给 {@link KbSpaceGuard} 校验（owner/ADMIN），越权抛 KbAccessDeniedException。
 * 不注册 @Component，统一由 KbImportConfiguration 以 @Bean 装配（避免双代理）。
 * ============================================================================
 */
@Aspect
public class KbImportPermissionAspect {

    private static final Logger log = LoggerFactory.getLogger(KbImportPermissionAspect.class);

    private final KbSpaceGuard guard;

    private final KbImportTaskRepository taskRepository;

    /**
     * 构造。
     *
     * @param guard          空间守卫
     * @param taskRepository 任务仓库
     */
    public KbImportPermissionAspect(KbSpaceGuard guard, KbImportTaskRepository taskRepository) {
        this.guard = guard;
        this.taskRepository = taskRepository;
    }

    /**
     * 环绕拦截：先校验归属，再执行目标方法。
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
        if (taskId != null) {
            final Long tid = taskId;
            KbImportTaskEntity task = taskRepository.findById(tid)
                    .orElseThrow(() -> new com.rag.common.BizException(
                            com.rag.common.ErrorCode.DOC_NOT_FOUND, "导入任务不存在: taskId=" + tid));
            kbId = task.getKbId();
            traceId = task.getTraceId();
            guard.ensureTaskOwner(task.getOwnerId(), user, traceId, taskId, kbId);
        } else {
            guard.ensureAccess(kbId, user, null);
        }
        log.debug("[KbImport] 权限校验通过 user={} kbId={} taskId={}", user, kbId, taskId);
        return joinPoint.proceed();
    }
}
