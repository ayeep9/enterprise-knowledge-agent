package com.rag.kb.space.aspect;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.pipeline.aspect.RequireKbOwner;
import com.rag.kb.recycle.aspect.RequireKbDocOwner;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.space.rbac.KbRbacService;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;

/**
 * ============================================================================
 * 空间 RBAC 切面 KbRbacAspect（P19）
 * ----------------------------------------------------------------------------
 * 拦截 {@link RequireKbRole}：解析 kbId（直接参数 / docId 反查 / taskId 反查），
 * 交给 {@link KbRbacService#require} 做生命周期 + 灰度 + 角色矩阵三重校验。
 * 不注册 @Component，由 KbSpaceConfiguration 以 @Bean 装配（避免双代理）。
 * 与旧注解共存：方法同时标注 @RequireKbOwner / @RequireKbDocOwner 时直接放行，
 * 由旧切面内部委派 RBAC，避免同一方法两次校验与两条审计。
 * ============================================================================
 */
@Aspect
public class KbRbacAspect {

    private static final Logger log = LoggerFactory.getLogger(KbRbacAspect.class);

    private final KbRbacService rbac;

    private final DocumentRepository documentRepository;

    private final KbImportTaskRepository taskRepository;

    /**
     * 构造。
     *
     * @param rbac               RBAC 服务
     * @param documentRepository 文档仓库（docId → kbId）
     * @param taskRepository     导入任务仓库（taskId → kbId）
     */
    public KbRbacAspect(KbRbacService rbac, DocumentRepository documentRepository,
                        KbImportTaskRepository taskRepository) {
        this.rbac = rbac;
        this.documentRepository = documentRepository;
        this.taskRepository = taskRepository;
    }

    /**
     * 环绕拦截：先做 RBAC 校验，再执行目标方法。
     *
     * @param pjp      连接点
     * @param required 注解
     * @return 目标方法返回值
     * @throws Throwable 目标方法异常
     */
    @Around("@annotation(required)")
    public Object around(ProceedingJoinPoint pjp, RequireKbRole required) throws Throwable {
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        Method method = signature.getMethod();
        if (method.isAnnotationPresent(RequireKbOwner.class)
                || method.isAnnotationPresent(RequireKbDocOwner.class)) {
            return pjp.proceed();
        }
        String[] names = signature.getParameterNames();
        Object[] args = pjp.getArgs();

        String userId = required.userId().isBlank()
                ? UserContext.currentUserId() : stringArg(names, args, required.userId());
        if (userId == null || userId.isBlank()) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "缺少用户身份");
        }
        String kbId = resolveKbId(required, names, args);
        if (kbId == null || kbId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "无法解析知识库空间参数（kbId/docId/taskId 均为空）");
        }
        String action = required.action().isBlank() ? method.getName() : required.action();
        rbac.require(kbId, userId, required.value(), required.write(), action, null);
        log.debug("[KbRbac] 校验通过 user={} kbId={} required={} action={}", userId, kbId, required.value(), action);
        return pjp.proceed();
    }

    /** 解析 kbId：直接参数优先，其次 docId、taskId 反查。 */
    private String resolveKbId(RequireKbRole required, String[] names, Object[] args) {
        if (!required.kbId().isBlank()) {
            String direct = stringArg(names, args, required.kbId());
            if (direct != null && !direct.isBlank()) {
                return direct;
            }
        }
        if (!required.docId().isBlank()) {
            Long docId = longArg(names, args, required.docId());
            if (docId != null) {
                DocEntity doc = documentRepository.findById(docId).orElse(null);
                if (doc != null) {
                    return doc.getKbId() == null || doc.getKbId().isBlank()
                            ? "kb-" + doc.getOwnerId() : doc.getKbId();
                }
            }
        }
        if (!required.taskId().isBlank()) {
            Long taskId = longArg(names, args, required.taskId());
            if (taskId != null) {
                KbImportTaskEntity task = taskRepository.findById(taskId).orElse(null);
                if (task != null) {
                    return task.getKbId();
                }
            }
        }
        return null;
    }

    private Long longArg(String[] names, Object[] args, String name) {
        Object value = argValue(names, args, name);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String stringArg(String[] names, Object[] args, String name) {
        Object value = argValue(names, args, name);
        return value == null ? null : value.toString();
    }

    private Object argValue(String[] names, Object[] args, String name) {
        if (names == null) {
            return null;
        }
        for (int i = 0; i < names.length && i < args.length; i++) {
            if (name.equals(names[i])) {
                return args[i];
            }
        }
        return null;
    }
}
