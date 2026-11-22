package com.rag.kb.space;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.pipeline.aspect.RequireKbOwner;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.space.aspect.KbRbacAspect;
import com.rag.kb.space.aspect.RequireKbRole;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RBAC 切面单测：kbId/docId/taskId 解析、角色传递、旧注解共存短路（P19 门禁④）。
 */
class KbRbacAspectTest {

    /** 被测目标：模拟带各种参数形态的业务方法。 */
    public static class Target {

        @RequireKbRole(value = KbRole.EDITOR, kbId = "kbId", action = "上传")
        public String upload(String kbId) {
            return "uploaded:" + kbId;
        }

        @RequireKbRole(value = KbRole.ADMIN, docId = "docId", action = "删除文档")
        public String deleteDoc(Long docId) {
            return "deleted:" + docId;
        }

        @RequireKbRole(value = KbRole.EDITOR, taskId = "taskId", action = "死信重推")
        public String retryDead(Long taskId) {
            return "retried:" + taskId;
        }

        @RequireKbRole(value = KbRole.READER, write = false)
        public String noSpace(String keyword) {
            return "none:" + keyword;
        }

        @RequireKbRole(value = KbRole.EDITOR, kbId = "kbId")
        @RequireKbOwner("kbId")
        public String legacy(String kbId) {
            return "legacy:" + kbId;
        }

        @RequireKbRole(value = KbRole.ADMIN, kbId = "kbId", userId = "actor", action = "代操作")
        public String asUser(String kbId, String actor) {
            return "as:" + actor;
        }
    }

    private KbRbacService rbac;
    private DocumentRepository documentRepository;
    private KbImportTaskRepository taskRepository;
    private Target target;

    @BeforeEach
    void setUp() {
        rbac = Mockito.mock(KbRbacService.class);
        documentRepository = Mockito.mock(DocumentRepository.class);
        taskRepository = Mockito.mock(KbImportTaskRepository.class);
        AspectJProxyFactory factory = new AspectJProxyFactory(new Target());
        factory.addAspect(new KbRbacAspect(rbac, documentRepository, taskRepository));
        target = factory.getProxy();
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void resolvesDirectKbIdParameter() {
        assertEquals("uploaded:kb-a", target.upload("kb-a"));
        verify(rbac).require(eq("kb-a"), eq("alice"), eq(KbRole.EDITOR), eq(true), eq("上传"), isNull());
    }

    @Test
    void resolvesKbIdFromDocument() {
        DocEntity doc = new DocEntity();
        doc.setDocId(9L);
        doc.setKbId("kb-doc");
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));
        assertEquals("deleted:9", target.deleteDoc(9L));
        verify(rbac).require(eq("kb-doc"), eq("alice"), eq(KbRole.ADMIN), eq(true), eq("删除文档"), isNull());
    }

    @Test
    void fallsBackToPersonalSpaceWhenDocumentHasNoKbId() {
        DocEntity doc = new DocEntity();
        doc.setDocId(10L);
        doc.setOwnerId("bob");
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));
        assertEquals("deleted:10", target.deleteDoc(10L));
        verify(rbac).require(eq("kb-bob"), eq("alice"), eq(KbRole.ADMIN), eq(true), eq("删除文档"), isNull());
    }

    @Test
    void resolvesKbIdFromImportTask() {
        KbImportTaskEntity task = new KbImportTaskEntity();
        task.setId(5L);
        task.setKbId("kb-task");
        when(taskRepository.findById(5L)).thenReturn(Optional.of(task));
        assertEquals("retried:5", target.retryDead(5L));
        verify(rbac).require(eq("kb-task"), eq("alice"), eq(KbRole.EDITOR), eq(true), eq("死信重推"), isNull());
    }

    @Test
    void rejectsWhenNoSpaceParameter() {
        BizException ex = assertThrows(BizException.class, () -> target.noSpace("x"));
        assertEquals(ErrorCode.BAD_REQUEST.getCode(), ex.getErrorCode().getCode());
        assertTrue(ex.getMessage().contains("无法解析知识库空间参数"));
        verify(rbac, never()).require(anyString(), anyString(), any(), anyBoolean(), anyString(), any());
    }

    @Test
    void legacyAnnotationShortCircuitsToOldAspect() {
        assertEquals("legacy:kb-z", target.legacy("kb-z"));
        verify(rbac, never()).require(anyString(), any(), any(), anyBoolean(), anyString(), any());
    }

    @Test
    void usesExplicitUserIdParameter() {
        assertEquals("as:root", target.asUser("kb-a", "root"));
        verify(rbac).require(eq("kb-a"), eq("root"), eq(KbRole.ADMIN), eq(true), eq("代操作"), isNull());
    }
}
