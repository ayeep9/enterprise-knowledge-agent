package com.rag.kb.feedback;

import com.rag.common.BizException;
import com.rag.kb.feedback.audit.FeedbackAuditSink;
import com.rag.kb.feedback.config.FeedbackProperties;
import com.rag.kb.feedback.model.FeedbackTypeEnum;
import com.rag.kb.feedback.model.UserFeedback;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import com.rag.agent.toolkit.session.SessionAccessDeniedException;
import com.rag.agent.toolkit.session.SessionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 反馈服务：回流判定、权限隔离、去重、列表范围（P24 门禁②③④⑤）。
 */
class UserFeedbackServiceTest {

    private DefaultListableBeanFactory factory;

    private FeedbackProperties props;

    private FeedbackQueueDispatcher dispatcher;

    private FeedbackDeduper deduper;

    private FeedbackMetrics metrics;

    private KbRbacService rbac;

    private RetrievalSampleRepository repository;

    private SessionManager sessionManager;

    private UserFeedbackService service;

    @BeforeEach
    void setUp() {
        factory = new DefaultListableBeanFactory();
        props = new FeedbackProperties();
        factory.registerSingleton("feedbackProperties", props);
        factory.registerSingleton("feedbackAuditSink",
                (FeedbackAuditSink) (event, operator, kbId, sessionId, messageId, traceId, detail) -> {
                });
        dispatcher = mock(FeedbackQueueDispatcher.class);
        deduper = new FeedbackDeduper();
        metrics = mock(FeedbackMetrics.class);
        rbac = mock(KbRbacService.class);
        repository = mock(RetrievalSampleRepository.class);
        sessionManager = mock(SessionManager.class);
        factory.registerSingleton("sessionManager", sessionManager);
        service = new UserFeedbackService(factory.getBeanProvider(FeedbackProperties.class), dispatcher,
                deduper, metrics, factory.getBeanProvider(FeedbackAuditSink.class), rbac, repository,
                factory.getBeanProvider(SessionManager.class));
    }

    private UserFeedback request(FeedbackTypeEnum type, String query) {
        return new UserFeedback(1L, "msg-1", "kb-alice", query, type, "备注", null, "exp1",
                "variant-A", null, null, "MISS", 12, List.of(), null, null);
    }

    @Test
    void submit_negativeByEditor_queuesReflow() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(false);
        when(rbac.roleOf("kb-alice", "alice")).thenReturn(KbRole.EDITOR);
        when(dispatcher.submit(any())).thenReturn(true);
        Map<String, Object> res = service.submit("alice", request(FeedbackTypeEnum.HALLUCINATION, "q1"));
        assertEquals("queued", res.get("reflow"));
        assertEquals(Boolean.TRUE, res.get("accepted"));
        verify(metrics).onSubmit(eq("HALLUCINATION"), eq("kb-alice"), eq("exp1"));
    }

    @Test
    void submit_thumbUp_neverReflows() {
        when(rbac.roleOf("kb-alice", "alice")).thenReturn(KbRole.OWNER);
        Map<String, Object> res = service.submit("alice", request(FeedbackTypeEnum.THUMB_UP, "q2"));
        assertEquals("skipped", res.get("reflow"));
        assertEquals("positive", res.get("skipReason"));
        verify(dispatcher, never()).submit(any());
    }

    @Test
    void submit_reader_skippedWhenEditorReflowOnly() {
        props.setEditorReflowOnly(true);
        when(rbac.isPlatformAdmin("bob")).thenReturn(false);
        when(rbac.roleOf("kb-alice", "bob")).thenReturn(KbRole.READER);
        Map<String, Object> res = service.submit("bob", request(FeedbackTypeEnum.IRRELEVANT, "q3"));
        assertEquals("skipped", res.get("reflow"));
        assertEquals("role-below-editor", res.get("skipReason"));
    }

    @Test
    void submit_readerReflowsWhenEditorOnlyDisabled() {
        props.setEditorReflowOnly(false);
        when(dispatcher.submit(any())).thenReturn(true);
        Map<String, Object> res = service.submit("bob", request(FeedbackTypeEnum.DOC_ERROR, "q4"));
        assertEquals("queued", res.get("reflow"));
    }

    @Test
    void submit_duplicateQueryWithinWindow_deduped() {
        when(rbac.roleOf("kb-alice", "alice")).thenReturn(KbRole.OWNER);
        when(dispatcher.submit(any())).thenReturn(true);
        service.submit("alice", request(FeedbackTypeEnum.INCOMPLETE, "同一问句"));
        Map<String, Object> second = service.submit("alice", request(FeedbackTypeEnum.INCOMPLETE, " 同一问句 "));
        assertEquals("dedupe", second.get("skipReason"));
        verify(metrics).onDedupeDrop();
    }

    @Test
    void submit_reflowDisabled_skips() {
        props.setReflowEnabled(false);
        when(rbac.roleOf("kb-alice", "alice")).thenReturn(KbRole.OWNER);
        Map<String, Object> res = service.submit("alice", request(FeedbackTypeEnum.HALLUCINATION, "q5"));
        assertEquals("reflow-disabled", res.get("skipReason"));
    }

    @Test
    void submit_masterSwitchOff_throws() {
        props.setEnabled(false);
        assertThrows(BizException.class,
                () -> service.submit("alice", request(FeedbackTypeEnum.HALLUCINATION, "q6")));
    }

    @Test
    void submit_missingKbId_throws() {
        UserFeedback bad = new UserFeedback(1L, "m", " ", "q", FeedbackTypeEnum.HALLUCINATION,
                null, null, null, null, null, null, null, null, null, null, null);
        assertThrows(BizException.class, () -> service.submit("alice", bad));
    }

    @Test
    void submit_otherUsersSession_denied() {
        when(rbac.roleOf("kb-alice", "bob")).thenReturn(KbRole.OWNER);
        when(sessionManager.isEnabled()).thenReturn(true);
        when(sessionManager.requireSession(eq(1L), eq("bob"), eq(false)))
                .thenThrow(new SessionAccessDeniedException("无权访问会话 1"));
        assertThrows(KbAccessDeniedException.class,
                () -> service.submit("bob", request(FeedbackTypeEnum.HALLUCINATION, "q7")));
    }

    @Test
    void list_platformAdmin_scopeAll() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        when(repository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(Page.empty());
        when(repository.findAll(any(Specification.class))).thenReturn(List.of());
        Map<String, Object> res = service.list("alice", "kb-alice", null, null, 0, 20);
        assertEquals("ALL", res.get("scope"));
        assertTrue(((Map<?, ?>) res.get("typeCounts")).containsKey("HALLUCINATION"));
    }

    @Test
    void list_readerWithoutSession_denied() {
        when(rbac.roleOf("kb-alice", "bob")).thenReturn(KbRole.READER);
        assertThrows(KbAccessDeniedException.class,
                () -> service.list("bob", "kb-alice", null, null, 0, 20));
    }

    @Test
    void list_readerWithOwnSession_scopeSelf() {
        when(rbac.roleOf("kb-alice", "bob")).thenReturn(KbRole.READER);
        when(sessionManager.isEnabled()).thenReturn(true);
        when(sessionManager.requireSession(eq(1L), eq("bob"), eq(false))).thenReturn(null);
        when(repository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(Page.empty());
        when(repository.findAll(any(Specification.class))).thenReturn(List.of());
        Map<String, Object> res = service.list("bob", "kb-alice", "1", null, 0, 20);
        assertEquals("SELF", res.get("scope"));
    }

    @Test
    void backlog_requiresEditor() {
        when(rbac.require(eq("kb-alice"), eq("bob"), eq(KbRole.EDITOR), eq(false), anyString(), any()))
                .thenThrow(new KbAccessDeniedException("需要 EDITOR"));
        assertThrows(KbAccessDeniedException.class, () -> service.backlog("bob", "kb-alice"));
    }

    @Test
    void backlog_editor_returnsCounts() {
        when(repository.countByKbIdAndSource(eq("kb-alice"), anyString())).thenReturn(5L);
        when(repository.countByKbIdAndSourceAndCreatedAtGreaterThanEqual(eq("kb-alice"), anyString(), any()))
                .thenReturn(2L);
        when(dispatcher.depth()).thenReturn(0);
        Map<String, Object> res = service.backlog("alice", "kb-alice");
        assertEquals(5L, res.get("totalReflowed"));
        assertEquals(2L, res.get("reflowedToday"));
        assertEquals(18L, res.get("remainingToday"));
        assertEquals(Boolean.TRUE, res.get("reflowEnabled"));
    }
}
