package com.rag.kb.diagnose;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.diagnose.audit.AlarmAuditPublisher;
import com.rag.kb.diagnose.config.AlarmPushProperties;
import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.metric.DiagnoseMetrics;
import com.rag.kb.diagnose.push.AlarmPushService;
import com.rag.kb.diagnose.rule.GroupMetric;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import com.rag.kb.entity.AlarmTicketEntity;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.AlarmTicketRepository;
import com.rag.kb.space.rbac.KbRole;
import com.rag.kb.space.rbac.KbRbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 告警工单服务单测（P25 门禁③④：去噪合并、静默抑制、上限丢弃、权限隔离）。 */
class AlarmTicketServiceTest {

    private AlarmTicketRepository repository;
    private KbRbacService rbac;
    private AlarmPushService pushService;
    private AlarmAuditPublisher audit;
    private DiagnoseMetrics metrics;
    private DiagnoseProperties properties;
    private AlarmTicketService service;

    @BeforeEach
    void setUp() {
        repository = mock(AlarmTicketRepository.class);
        rbac = mock(KbRbacService.class);
        pushService = mock(AlarmPushService.class);
        audit = mock(AlarmAuditPublisher.class);
        metrics = mock(DiagnoseMetrics.class);
        properties = new DiagnoseProperties();
        service = new AlarmTicketService(repository, rbac, pushService, audit, metrics, properties,
                new AlarmPushProperties(), null);
        when(repository.save(any(AlarmTicketEntity.class))).thenAnswer(inv -> {
            AlarmTicketEntity t = inv.getArgument(0);
            if (t.getTicketId() == null) {
                t.setTicketId(900L);
            }
            return t;
        });
        when(pushService.push(any(AlarmTicketEntity.class))).thenReturn("PUSHED");
    }

    @Test
    void createsNewTicketAndPushes() {
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndTriggerRuleAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
                anyString(), anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.countByStatus(AlarmTicketService.OPEN)).thenReturn(0L);

        Map<String, Object> result = service.createOrMerge(finding("kb-a"), snapshot(), "trace-1");

        assertEquals("created", result.get("kind"));
        assertEquals(900L, result.get("ticketId"));
        verify(repository, org.mockito.Mockito.atLeastOnce()).save(any(AlarmTicketEntity.class));
        verify(metrics).onTicketCreated();
        verify(audit).onEvent(eq(AlarmAuditPublisher.ALARM_TRIGGERED), eq("system"), eq(900L), eq("kb-a"),
                eq("trace-1"), eq(true), anyString());
        verify(pushService).push(any(AlarmTicketEntity.class));
    }

    @Test
    void mergesIntoRecentOpenTicketWithinDedupeWindow() {
        AlarmTicketEntity recent = ticket(501L, "kb-a", AlarmTicketService.OPEN);
        recent.setRepeatCount(1);
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndTriggerRuleAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
                anyString(), anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.of(recent));

        Map<String, Object> result = service.createOrMerge(finding("kb-a"), snapshot(), "trace-2");

        assertEquals("merged", result.get("kind"));
        assertEquals(501L, result.get("ticketId"));
        assertEquals(2, recent.getRepeatCount());
        verify(metrics).onMerged();
        verify(pushService, never()).push(any());
        verify(audit).onEvent(eq(AlarmAuditPublisher.ALARM_MERGED), eq("system"), eq(501L), eq("kb-a"),
                eq("trace-2"), eq(true), anyString());
    }

    @Test
    void suppressesWhenTicketSilenced() {
        AlarmTicketEntity silenced = ticket(502L, "kb-a", AlarmTicketService.SILENCED);
        silenced.setSilenceUntil(LocalDateTime.now().plusMinutes(10));
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.of(silenced));

        Map<String, Object> result = service.createOrMerge(finding("kb-a"), snapshot(), "trace-3");

        assertEquals("suppressed", result.get("kind"));
        assertEquals(502L, result.get("ticketId"));
        verify(metrics).onSuppressed();
        verify(repository, never()).save(any(AlarmTicketEntity.class));
        verify(pushService, never()).push(any());
    }

    @Test
    void dropsWhenOpenTicketLimitReached() {
        properties.setMaxOpenTickets(1);
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndTriggerRuleAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
                anyString(), anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.countByStatus(AlarmTicketService.OPEN)).thenReturn(1L);

        Map<String, Object> result = service.createOrMerge(finding("kb-a"), snapshot(), "trace-4");

        assertEquals("dropped", result.get("kind"));
        verify(metrics).onDropped();
        verify(repository, never()).save(any(AlarmTicketEntity.class));
        verify(audit).onEvent(eq(AlarmAuditPublisher.ALARM_DROPPED), eq("system"), eq(null), eq("kb-a"),
                eq("trace-4"), eq(false), anyString());
    }

    @Test
    void keepsTicketWhenPushFails() {
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndTriggerRuleAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
                anyString(), anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.countByStatus(AlarmTicketService.OPEN)).thenReturn(0L);
        when(pushService.push(any(AlarmTicketEntity.class))).thenThrow(new IllegalStateException("webhook down"));

        Map<String, Object> result = service.createOrMerge(finding("kb-a"), snapshot(), "trace-5");

        assertEquals("created", result.get("kind"));
        verify(metrics).onTicketCreated();
        verify(metrics, never()).onPushFailed();
    }

    @Test
    void nullKbIdBecomesGlobalScope() {
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.findFirstBySpaceIdAndRootCauseTypeAndTriggerRuleAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
                anyString(), anyString(), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(Optional.empty());
        when(repository.countByStatus(AlarmTicketService.OPEN)).thenReturn(0L);
        RuleFinding global = new RuleFinding("TOOL_CALL_ERROR", RootCauseType.UNKNOWN, null, null, null, null,
                3.0, 5.0, "工具失败 5 次", List.of(), "trace-g");

        service.createOrMerge(global, snapshot(), "trace-6");

        verify(repository).findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                eq(RuleFinding.GLOBAL_SCOPE), anyString(), anyString(), any(LocalDateTime.class));
    }

    @Test
    void listAllSpacesRequiresPlatformAdmin() {
        when(rbac.isPlatformAdmin("bob")).thenReturn(false);
        assertThrows(KbAccessDeniedException.class, () -> service.list("bob", null, null, null, 0, 20));
    }

    @Test
    void readerCanListOwnSpace() {
        AlarmTicketEntity t = ticket(601L, "kb-a", AlarmTicketService.OPEN);
        when(repository.findBySpaceId(eq("kb-a"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(t)));
        Map<String, Object> data = service.list("bob", "kb-a", null, null, 0, 20);
        assertEquals(1L, data.get("total"));
        assertEquals("kb-a", data.get("spaceId"));
        assertNotNull(data.get("items"));
        verify(rbac).require(eq("kb-a"), eq("bob"), eq(KbRole.READER), eq(false), eq("alarm-list"), anyString());
    }

    @Test
    void readerCannotExportSpaceTickets() {
        org.mockito.Mockito.doThrow(new KbAccessDeniedException("角色权限不足：需要 ADMIN，当前 READER"))
                .when(rbac).require(eq("kb-a"), eq("bob"), eq(KbRole.ADMIN), eq(true), eq("alarm-export"),
                        anyString());

        assertThrows(KbAccessDeniedException.class, () -> service.export("bob", "kb-a", null));
        verify(repository, never()).findBySpaceIdOrderByTicketIdDesc(anyString(), any(Pageable.class));
    }

    @Test
    void resolveRejectsAlreadyResolvedTicket() {
        AlarmTicketEntity t = ticket(701L, "kb-a", AlarmTicketService.RESOLVED);
        when(repository.findById(701L)).thenReturn(Optional.of(t));
        BizException e = assertThrows(BizException.class, () -> service.resolve("alice", 701L, "dup"));
        assertTrue(e.getMessage().contains("工单已处理"), e.getMessage());
        assertEquals(2022, ErrorCode.ALARM_TICKET_STATE_INVALID.getCode());
    }

    @Test
    void silenceMarksTicketSilenced() {
        AlarmTicketEntity t = ticket(801L, "kb-a", AlarmTicketService.OPEN);
        when(repository.findById(801L)).thenReturn(Optional.of(t));
        Map<String, Object> view = service.silence("alice", 801L, 30);
        assertEquals(AlarmTicketService.SILENCED, t.getStatus());
        assertTrue(t.getSilenceUntil().isAfter(LocalDateTime.now().plusMinutes(29)));
        assertEquals(AlarmTicketService.SILENCED, view.get("status"));
        verify(rbac).require(eq("kb-a"), eq("alice"), eq(KbRole.ADMIN), eq(true), eq("alarm-silence"), anyString());
        verify(audit).onEvent(eq(AlarmAuditPublisher.ALARM_SILENCED), eq("alice"), eq(801L), eq("kb-a"),
                anyString(), eq(true), anyString());
    }

    @Test
    void detailLinksPointToUsableEndpoints() {
        AlarmTicketEntity t = ticket(901L, "kb-a", AlarmTicketService.OPEN);
        t.setExpId("exp1");
        t.setExpVersion("variant-A");
        when(repository.findById(901L)).thenReturn(Optional.of(t));
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);

        Map<String, Object> view = service.detail("alice", 901L);

        @SuppressWarnings("unchecked")
        Map<String, Object> links = (Map<String, Object>) view.get("links");
        assertNotNull(links);
        assertTrue(String.valueOf(links.get("evaluation")).contains("/api/kb/evaluation/report?kbId=kb-a"));
        assertTrue(String.valueOf(links.get("feedback")).contains("/api/kb/feedback/list?kbId=kb-a"));
        assertTrue(String.valueOf(links.get("sampleBacklog")).contains("/api/kb/feedback/sample-backlog?kbId=kb-a"));
        assertTrue(links.values().stream().noneMatch(v -> String.valueOf(v).contains("/task/samples")),
                "P23 task/samples 必须带 taskId，不能作为静态链接");
    }

    @Test
    void globalTicketLinksOnlyExposeToolAudit() {
        AlarmTicketEntity t = ticket(902L, RuleFinding.GLOBAL_SCOPE, AlarmTicketService.OPEN);
        when(repository.findById(902L)).thenReturn(Optional.of(t));
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);

        Map<String, Object> view = service.detail("alice", 902L);

        @SuppressWarnings("unchecked")
        Map<String, Object> links = (Map<String, Object>) view.get("links");
        assertEquals("/internal/tool-audit/list?success=false", links.get("toolAudit"));
        assertTrue(!links.containsKey("evaluation"));
        assertTrue(!links.containsKey("feedback"));
    }

    private RuleFinding finding(String kbId) {
        return new RuleFinding("LOW_RECALL", RootCauseType.LOW_RECALL, kbId, "exp1", "variant-A", "sig1",
                0.5, 0.8, "低召回占比 0.80", new ArrayList<>(List.of(1L, 2L)), "trace-s");
    }

    private MetricSnapshot snapshot() {
        MetricSnapshot s = new MetricSnapshot();
        s.setKbId("kb-a");
        s.setFrom(LocalDateTime.now().minusMinutes(5));
        s.setTo(LocalDateTime.now());
        s.setSampleCount(10);
        GroupMetric overall = new GroupMetric();
        overall.setKbId("kb-a");
        overall.setSampleCount(10);
        overall.setLowRecallRatio(0.8);
        s.setOverall(overall);
        s.setGroups(new ArrayList<>());
        return s;
    }

    private AlarmTicketEntity ticket(long id, String spaceId, String status) {
        AlarmTicketEntity t = new AlarmTicketEntity();
        t.setTicketId(id);
        t.setSpaceId(spaceId);
        t.setRootCauseType(RootCauseType.LOW_RECALL.name());
        t.setTriggerRule("LOW_RECALL");
        t.setStatus(status);
        t.setCreateTime(LocalDateTime.now().minusMinutes(1));
        t.setUpdateTime(LocalDateTime.now().minusMinutes(1));
        t.setRepeatCount(1);
        return t;
    }
}
