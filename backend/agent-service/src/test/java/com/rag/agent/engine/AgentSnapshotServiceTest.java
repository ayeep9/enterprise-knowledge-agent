package com.rag.agent.engine;

import com.rag.common.entity.AgentSnapshotEntity;
import com.rag.common.repository.AgentSnapshotRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P26 交付物 #5：会话快照服务单测（落库 / CAS 续跑 / 拒绝终止 / 记忆解析）。
 */
class AgentSnapshotServiceTest {

    private AgentSnapshotRepository repository;
    private AgentSnapshotService service;

    @BeforeEach
    void setUp() {
        repository = mock(AgentSnapshotRepository.class);
        service = new AgentSnapshotService(repository);
        when(repository.save(any(AgentSnapshotEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void savePending_insertsNewSnapshotWithMemoryJson() {
        when(repository.findByTaskId("t1")).thenReturn(Optional.empty());

        AgentSnapshotEntity saved = service.savePending("t1", 9L, "alice", "spring-ai-alibaba",
                "删除文档 12", List.of(AgentSnapshotService.message("user", "删除文档 12")),
                "delete_doc", Map.of("docId", 12L), 55L);

        assertEquals("t1", saved.getTaskId());
        assertEquals(9L, saved.getSessionId());
        assertEquals("alice", saved.getUserId());
        assertEquals(AgentSnapshotService.STATUS_PENDING, saved.getStatus());
        assertEquals("delete_doc", saved.getPendingTool());
        assertEquals(55L, saved.getApprovalId());
        assertEquals(0, saved.getResumeCount());
        assertNull(saved.getFinalAnswer());
        assertNotNull(saved.getCreateTime());
        assertTrue(saved.getMessagesJson().contains("\"role\":\"user\""), saved.getMessagesJson());
        assertTrue(saved.getPendingArgs().contains("12"), saved.getPendingArgs());
    }

    @Test
    void savePending_overwritesPreviousAttemptAndKeepsCreateTime() {
        LocalDateTime created = LocalDateTime.of(2026, 1, 1, 8, 0);
        AgentSnapshotEntity existing = new AgentSnapshotEntity();
        existing.setTaskId("t1");
        existing.setStatus(AgentSnapshotService.STATUS_REJECTED);
        existing.setCreateTime(created);
        existing.setResumeCount(3);
        existing.setFinalAnswer("旧答案");
        when(repository.findByTaskId("t1")).thenReturn(Optional.of(existing));

        AgentSnapshotEntity saved = service.savePending("t1", 9L, "alice", "spring-ai-alibaba",
                "再试一次", List.of(), "delete_doc", Map.of("docId", 12L), 56L);

        assertEquals(AgentSnapshotService.STATUS_PENDING, saved.getStatus());
        assertEquals(created, saved.getCreateTime(), "首次创建时间不得被覆盖");
        assertEquals(0, saved.getResumeCount());
        assertNull(saved.getFinalAnswer());
        assertEquals(56L, saved.getApprovalId());
    }

    @Test
    void markResumed_usesCasAndReportsConflict() {
        when(repository.casResume(eq("t1"), eq(AgentSnapshotService.STATUS_RESUMED), eq("答案"), any()))
                .thenReturn(1);
        assertTrue(service.markResumed("t1", "答案"));

        when(repository.casResume(eq("t2"), any(), any(), any())).thenReturn(0);
        assertFalse(service.markResumed("t2", "答案"), "重复续跑必须被 CAS 拦截");
    }

    @Test
    void markRejected_updatesStatus() {
        when(repository.markRejected(eq("t1"), any())).thenReturn(1);
        assertTrue(service.markRejected("t1"));
    }

    @Test
    void readMessages_parsesJsonAndToleratesCorruption() {
        AgentSnapshotEntity ok = new AgentSnapshotEntity();
        ok.setTaskId("t1");
        ok.setMessagesJson("[{\"role\":\"user\",\"content\":\"hi\"}]");

        List<Map<String, String>> messages = service.readMessages(ok);
        assertEquals(1, messages.size());
        assertEquals("user", messages.get(0).get("role"));
        assertEquals("hi", messages.get(0).get("content"));

        AgentSnapshotEntity broken = new AgentSnapshotEntity();
        broken.setTaskId("t2");
        broken.setMessagesJson("not-json");
        assertTrue(service.readMessages(broken).isEmpty());
        assertTrue(service.readMessages(null).isEmpty());
    }

    @Test
    void find_delegatesToRepository() {
        AgentSnapshotEntity e = new AgentSnapshotEntity();
        e.setTaskId("t1");
        when(repository.findByTaskId("t1")).thenReturn(Optional.of(e));

        assertEquals(Optional.of(e), service.find("t1"));
        verify(repository).findByTaskId("t1");
    }

    @Test
    void message_buildsRoleContentPair() {
        Map<String, String> m = AgentSnapshotService.message("assistant", null);
        assertEquals("assistant", m.get("role"));
        assertEquals("", m.get("content"));
    }
}
