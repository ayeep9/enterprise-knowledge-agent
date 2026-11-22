package com.rag.kb.recycle.aspect;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P18 文档级权限切面单测（门禁⑤）：owner/ADMIN 放行，非 owner 与跨空间 403 且审计 DENIED。
 */
class KbDocPermissionAspectTest {

    private DocumentRepository documentRepository;
    private KbSpaceGuard spaceGuard;
    private RecycleAuditPublisher auditPublisher;
    private KbDocPermissionAspect aspect;

    private ProceedingJoinPoint pjp;
    private Method method;

    @BeforeEach
    void setUp() throws Throwable {
        documentRepository = mock(DocumentRepository.class);
        spaceGuard = mock(KbSpaceGuard.class);
        auditPublisher = mock(RecycleAuditPublisher.class);
        aspect = new KbDocPermissionAspect(documentRepository, spaceGuard, auditPublisher);

        method = Demo.class.getDeclaredMethod("delete", Long.class, String.class, String.class);
        MethodSignature signature = mock(MethodSignature.class);
        when(signature.getMethod()).thenReturn(method);
        when(signature.getParameterNames()).thenReturn(new String[]{"docId", "kbId", "userId"});
        pjp = mock(ProceedingJoinPoint.class);
        when(pjp.getSignature()).thenReturn(signature);
        when(pjp.proceed()).thenReturn("proceeded");

        when(spaceGuard.resolveKbId(any(), anyString())).thenReturn("kb-alice");
    }

    private DocEntity doc(String owner, String kbId) {
        DocEntity doc = new DocEntity();
        doc.setDocId(9L);
        doc.setOwnerId(owner);
        doc.setKbId(kbId);
        doc.setStatus("PROCESSED");
        return doc;
    }

    @Test
    @DisplayName("owner 本人 → 放行")
    void ownerPasses() throws Throwable {
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc("alice", "kb-alice")));
        when(pjp.getArgs()).thenReturn(new Object[]{9L, "kb-alice", "alice"});

        Object result = aspect.around(pjp, method.getAnnotation(RequireKbDocOwner.class));

        assertEquals("proceeded", result);
        verifyNoInteractions(auditPublisher);
    }

    @Test
    @DisplayName("ADMIN 非 owner → 放行")
    void adminPasses() throws Throwable {
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc("alice", "kb-alice")));
        when(spaceGuard.isAdmin("root")).thenReturn(true);
        when(pjp.getArgs()).thenReturn(new Object[]{9L, "kb-alice", "root"});

        assertEquals("proceeded", aspect.around(pjp, method.getAnnotation(RequireKbDocOwner.class)));
    }

    @Test
    @DisplayName("普通用户操作他人文档 → 403 + 审计 DENIED")
    void strangerDenied() {
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc("alice", "kb-alice")));
        when(spaceGuard.isAdmin("bob")).thenReturn(false);
        when(pjp.getArgs()).thenReturn(new Object[]{9L, "kb-alice", "bob"});

        assertThrows(KbAccessDeniedException.class,
                () -> aspect.around(pjp, method.getAnnotation(RequireKbDocOwner.class)));
        verify(auditPublisher).publish(eq(ImportAuditStatus.DENIED), eq("bob"), any(),
                eq("kb-alice"), eq(9L), anyString(), eq(0L));
    }

    @Test
    @DisplayName("文档不存在 → DOC_NOT_FOUND")
    void missingDocRejected() {
        when(documentRepository.findById(9L)).thenReturn(Optional.empty());
        when(pjp.getArgs()).thenReturn(new Object[]{9L, "kb-alice", "alice"});

        BizException ex = assertThrows(BizException.class,
                () -> aspect.around(pjp, method.getAnnotation(RequireKbDocOwner.class)));
        assertEquals(ErrorCode.DOC_NOT_FOUND, ex.getErrorCode());
    }

    @Test
    @DisplayName("跨知识库空间 → 403 + 审计 DENIED")
    void crossSpaceDenied() {
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc("alice", "kb-alice")));
        when(spaceGuard.resolveKbId(eq("kb-other"), anyString())).thenReturn("kb-other");
        when(pjp.getArgs()).thenReturn(new Object[]{9L, "kb-other", "alice"});

        assertThrows(KbAccessDeniedException.class,
                () -> aspect.around(pjp, method.getAnnotation(RequireKbDocOwner.class)));
        verify(auditPublisher).publish(eq(ImportAuditStatus.DENIED), eq("alice"), any(),
                eq("kb-other"), eq(9L), anyString(), eq(0L));
    }

    @Test
    @DisplayName("历史文档 kbId 为空 → 按 kb-{owner} 判定，不误拒")
    void blankKbIdFallsBackToOwnerSpace() throws Throwable {
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc("alice", null)));
        when(pjp.getArgs()).thenReturn(new Object[]{9L, "kb-alice", "alice"});

        assertEquals("proceeded", aspect.around(pjp, method.getAnnotation(RequireKbDocOwner.class)));
    }

    /** 切面目标方法占位（仅用于取 @RequireKbDocOwner 注解与参数名）。 */
    static class Demo {
        @RequireKbDocOwner
        public String delete(Long docId, String kbId, String userId) {
            return "ok";
        }
    }
}
