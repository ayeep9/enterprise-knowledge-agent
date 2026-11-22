package com.rag.kb.recycle.aspect;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import com.rag.kb.space.aspect.RequireKbRole;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;

import java.lang.reflect.Method;

/**
 * ============================================================================
 * 文档级权限切面 KbDocPermissionAspect（P18 建立，P19 接入 RBAC）
 * ----------------------------------------------------------------------------
 * 由 KbImportConfiguration 以 @Bean 装配（避免 @Aspect + @Component 双代理）。
 * rbac-enabled=true（P19 默认）：按 docId 反查文档所属空间，委派
 *   {@link KbRbacService#require} 做角色矩阵校验（角色取方法上的 @RequireKbRole，
 *   缺省 ADMIN），跨空间 kbId 参数与文档 kbId 不一致同样 403；
 * rbac-enabled=false（回滚）：走 P18 原 owner/ADMIN + 跨空间校验逻辑。
 * ============================================================================
 */
@Slf4j
@Aspect
public class KbDocPermissionAspect {

    private final DocumentRepository documentRepository;
    private final KbSpaceGuard spaceGuard;
    private final RecycleAuditPublisher auditPublisher;
    private final KbRbacService rbac;
    private final KbSpaceProperties spaceProperties;

    /**
     * P18 构造（保留：单测与 rbac 未装配场景）。
     *
     * @param documentRepository 文档仓库
     * @param spaceGuard         空间守卫
     * @param auditPublisher     回收站审计
     */
    public KbDocPermissionAspect(DocumentRepository documentRepository,
                                 KbSpaceGuard spaceGuard,
                                 RecycleAuditPublisher auditPublisher) {
        this(documentRepository, spaceGuard, auditPublisher, null, null);
    }

    /**
     * P19 构造：额外注入 RBAC 服务与空间配置。
     *
     * @param documentRepository 文档仓库
     * @param spaceGuard         空间守卫
     * @param auditPublisher     回收站审计
     * @param rbac               RBAC 服务
     * @param spaceProperties    空间配置
     */
    public KbDocPermissionAspect(DocumentRepository documentRepository,
                                 KbSpaceGuard spaceGuard,
                                 RecycleAuditPublisher auditPublisher,
                                 KbRbacService rbac,
                                 KbSpaceProperties spaceProperties) {
        this.documentRepository = documentRepository;
        this.spaceGuard = spaceGuard;
        this.auditPublisher = auditPublisher;
        this.rbac = rbac;
        this.spaceProperties = spaceProperties;
    }

    /**
     * 环绕拦截：先校验文档权限，再执行目标方法。
     *
     * @param pjp      连接点
     * @param required 注解
     * @return 目标方法返回值
     * @throws Throwable 目标方法异常
     */
    @Around("@annotation(required)")
    public Object around(ProceedingJoinPoint pjp, RequireKbDocOwner required) throws Throwable {
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        Method method = signature.getMethod();
        String[] names = signature.getParameterNames();
        Object[] args = pjp.getArgs();

        Long docId = longArg(method, names, args, required.docId());
        String requestKbId = stringArg(method, names, args, required.kbId());
        String userId = stringArg(method, names, args, required.userId());

        if (docId == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "缺少文档 ID 参数 " + required.docId());
        }
        DocEntity doc = documentRepository.findById(docId)
                .orElseThrow(() -> new BizException(ErrorCode.DOC_NOT_FOUND, String.valueOf(docId)));
        String docKbId = doc.getKbId() == null || doc.getKbId().isBlank()
                ? "kb-" + doc.getOwnerId()
                : doc.getKbId();

        boolean rbacOn = rbac != null && spaceProperties != null && spaceProperties.isRbacEnabled();
        if (rbacOn) {
            if (requestKbId != null && !requestKbId.isBlank()
                    && !spaceGuard.resolveKbId(requestKbId, userId).equals(docKbId)) {
                deny(doc, requestKbId, userId,
                        "跨知识库空间操作 docId=" + docId + " docKbId=" + docKbId + " requestKbId=" + requestKbId);
            }
            RequireKbRole roleAnnotation = method.getAnnotation(RequireKbRole.class);
            KbRole requiredRole = roleAnnotation == null ? KbRole.ADMIN : roleAnnotation.value();
            rbac.require(docKbId, userId, requiredRole, true, "文档:" + method.getName(), null);
            return pjp.proceed();
        }

        boolean owner = doc.getOwnerId() != null && doc.getOwnerId().equals(userId);
        boolean admin = !owner && spaceGuard.isAdmin(userId);
        if (!owner && !admin) {
            deny(doc, requestKbId, userId, "非文档所有者且非管理员，禁止操作 docId=" + docId);
        }
        if (requestKbId != null && !requestKbId.isBlank()) {
            String expected = spaceGuard.resolveKbId(requestKbId, userId);
            if (!expected.equals(docKbId)) {
                deny(doc, requestKbId, userId,
                        "跨知识库空间操作 docId=" + docId + " docKbId=" + docKbId + " requestKbId=" + requestKbId);
            }
        }
        return pjp.proceed();
    }

    private void deny(DocEntity doc, String kbId, String userId, String reason) {
        log.warn("[KbDocGuard] 拒绝访问 {}", reason);
        auditPublisher.publish(ImportAuditStatus.DENIED, userId, null,
                kbId == null ? doc.getKbId() : kbId, doc.getDocId(), reason, 0L);
        throw new KbAccessDeniedException(reason);
    }

    /** 按参数名取 Long（值可能是 Long/Integer/String）。 */
    private Long longArg(Method method, String[] names, Object[] args, String name) {
        Object value = argValue(method, names, args, name);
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

    /** 按参数名取 String。 */
    private String stringArg(Method method, String[] names, Object[] args, String name) {
        Object value = argValue(method, names, args, name);
        return value == null ? null : value.toString();
    }

    private Object argValue(Method method, String[] names, Object[] args, String name) {
        if (names == null || name == null || name.isBlank()) {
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
