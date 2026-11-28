package com.rag.agent.engine;

import com.rag.agent.service.agent.AgentContext;
import com.rag.agent.service.agent.AgentContextService;
import com.rag.agent.service.agent.AgentState;
import com.rag.agent.service.agent.AgentStateMachine;
import com.rag.agent.service.agent.HumanApprovalService;
import com.rag.agent.service.agent.MainAgent;
import com.rag.common.config.AgentProperties;
import com.rag.common.entity.ApprovalEntity;
import com.rag.common.repository.DocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P26 门禁④：SpringAI 侧高危挂起协调器单测（状态机/审批单/快照话术与自研一致）。
 */
class HighRiskApprovalCoordinatorTest {

    private HumanApprovalService approvalService;
    private AgentContextService ctxService;
    private AgentSnapshotService snapshotService;
    private DocumentRepository docRepo;
    private HighRiskApprovalCoordinator coordinator;

    @BeforeEach
    void setUp() {
        approvalService = mock(HumanApprovalService.class);
        ctxService = mock(AgentContextService.class);
        snapshotService = mock(AgentSnapshotService.class);
        docRepo = mock(DocumentRepository.class);
        coordinator = new HighRiskApprovalCoordinator(approvalService, new AgentStateMachine(),
                ctxService, snapshotService, docRepo, new AgentProperties());

        ApprovalEntity approval = new ApprovalEntity();
        approval.setApprovalId(55L);
        approval.setTaskId("t1");
        approval.setAction("delete_doc");
        approval.setStatus("PENDING");
        when(approvalService.createRequest(anyString(), any(), anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(approval);
    }

    @Test
    void suspend_unresolvedDocId_failsFastWithoutApproval() {
        MainAgent.MainAgentResult r = coordinator.suspend("t1", 9L, "alice", "帮我删除那个文档",
                Set.of(1L), "spring-ai-alibaba");

        assertTrue(r.reply().contains("高危操作解析失败"), r.reply());
        assertNull(r.approvalId());
        verify(approvalService, never()).createRequest(anyString(), any(), anyString(), anyString(), any(), anyString(), anyString());
        verify(snapshotService, never()).savePending(anyString(), any(), anyString(), anyString(), anyString(),
                anyList(), anyString(), any(), any());
    }

    @Test
    void suspend_persistsContextApprovalAndSnapshot() {
        when(docRepo.existsById(12L)).thenReturn(true);

        MainAgent.MainAgentResult r = coordinator.suspend("t1", 9L, "alice", "删除文档 12",
                Set.of(1L, 2L), "spring-ai-alibaba");

        assertEquals(55L, r.approvalId());
        assertTrue(r.reply().contains("审批编号 55"), r.reply());
        assertEquals("DECISION", r.steps().get(0).type());
        assertEquals("ANSWER", r.steps().get(r.steps().size() - 1).type());

        ArgumentCaptor<AgentContext> ctxCaptor = ArgumentCaptor.forClass(AgentContext.class);
        verify(ctxService, atLeastOnce()).save(ctxCaptor.capture());
        AgentContext last = ctxCaptor.getValue();
        assertEquals(AgentState.WAITING_APPROVAL, last.getState());
        assertEquals("HIGH_RISK", last.getIntent());
        assertEquals("alice", last.getUserId());

        verify(approvalService).createRequest(eq("t1"), eq(9L), eq("alice"), eq("delete_doc"),
                any(), eq("doc#12"), contains("删除文档 12"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> argsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(snapshotService).savePending(eq("t1"), eq(9L), eq("alice"), eq("spring-ai-alibaba"),
                eq("删除文档 12"), anyList(), eq("delete_doc"), argsCaptor.capture(), eq(55L));
        assertEquals(12L, argsCaptor.getValue().get("docId"));
    }

    @Test
    void suspend_missingDocument_annotatesReasonButStillSuspends() {
        when(docRepo.existsById(12L)).thenReturn(false);

        MainAgent.MainAgentResult r = coordinator.suspend("t1", 9L, "alice", "删除文档 12",
                Set.of(), "spring-ai-alibaba");

        assertEquals(55L, r.approvalId());
        verify(approvalService).createRequest(eq("t1"), eq(9L), eq("alice"), eq("delete_doc"),
                any(), eq("doc#12"), contains("未找到 docId=12"));
    }

    @Test
    void suspend_docRepositoryFailure_doesNotBlockApproval() {
        when(docRepo.existsById(12L)).thenThrow(new RuntimeException("db down"));

        MainAgent.MainAgentResult r = coordinator.suspend("t1", 9L, "alice", "删除文档 12",
                Set.of(), "spring-ai-alibaba");

        assertEquals(55L, r.approvalId());
        verify(snapshotService).savePending(eq("t1"), eq(9L), eq("alice"), eq("spring-ai-alibaba"),
                eq("删除文档 12"), anyList(), eq("delete_doc"), any(), eq(55L));
    }
}
