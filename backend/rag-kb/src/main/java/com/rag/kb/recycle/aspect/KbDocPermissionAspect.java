package com.rag.kb.recycle.aspect;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;

import java.lang.reflect.Method;

/**
 * ============================================================================
 * 文档级权限切面 KbDocPermissionAspect（P18）
 * ----------------------------------------------------------------------------
 * 由 KbImportConfiguration 以 @Bean 装配（避免 @Aspect + @Component 双代理）。
 * 规则（与 KbSpaceGuard 对齐）：
 *   1. 文档必须存在，否则 DOC_NOT_FOUND；
 *   2. 操作人必须是文档 owner 或 ADMIN，否则审计 DENIED + 403 KbAccessDeniedException；
 *   3. 传入 kbId 与文档所属 kbId 不一致 → 跨空间操作，同样 403 + DENIED；
 *   4. 文档 kbId 为空（P3 历史文档）时按「个人默认空间 kb-{owner}」判定。
 * ============================================================================
 */
@Slf4j
@Aspect
public class KbDocPermissionAspect {

    private final DocumentRepository documentRepository;
    private final KbSpaceGuard spaceGuard;
    private final RecycleAuditPublisher auditPublisher;

    public KbDocPermissionAspect(DocumentRepository documentRepository,
                                 KbSpaceGuard spaceGuard,
                                 RecycleAuditPublisher auditPublisher) {
        this.documentRepository = documentRepository;
        this.spaceGuard = spaceGuard;
        this.auditPublisher = auditPublisher;
    }

    @Around("@annotation(required)")
    public Object around(ProceedingJoinPoint pjp, RequireKbDocOwner required) throws Throwable {
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        Method method = signature.getMethod();
        String[] names = signature.getParameterNames();
        Object[] args = pjp.getArgs();

        Long docId = longArg(method, names, args, required.docId());
        String kbId = stringArg(method, names, args, required.kbId());
        String userId = stringArg(method, names, args, required.userId());

        if (docId == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "缺少文档 ID 参数 " + required.docId());
        }
        DocEntity doc = documentRepository.findById(docId)
                .orElseThrow(() -> new BizException(ErrorCode.DOC_NOT_FOUND, String.valueOf(docId)));

        boolean owner = doc.getOwnerId() != null && doc.getOwnerId().equals(userId);
        boolean admin = !owner && spaceGuard.isAdmin(userId);
        if (!owner && !admin) {
            deny(doc, kbId, userId, "非文档所有者且非管理员，禁止操作 docId=" + docId);
        }
        if (kbId != null && !kbId.isBlank()) {
            String expected = spaceGuard.resolveKbId(kbId, userId);
            String actual = doc.getKbId() == null || doc.getKbId().isBlank()
                    ? "kb-" + doc.getOwnerId()
                    : doc.getKbId();
            if (!expected.equals(actual)) {
                deny(doc, kbId, userId, "跨知识库空间操作 docId=" + docId + " docKbId=" + actual + " requestKbId=" + kbId);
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
