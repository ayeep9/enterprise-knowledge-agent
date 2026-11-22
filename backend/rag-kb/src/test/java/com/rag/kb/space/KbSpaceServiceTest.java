package com.rag.kb.space;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceEntity;
import com.rag.kb.entity.KbSpaceMemberEntity;
import com.rag.kb.repository.KbSpaceMemberRepository;
import com.rag.kb.repository.KbSpaceRepository;
import com.rag.kb.space.audit.SpaceAuditEvent;
import com.rag.kb.space.audit.SpaceAuditPublisher;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 空间生命周期服务单测（P19 门禁①）。
 */
class KbSpaceServiceTest {

    private KbSpaceRepository spaceRepository;
    private KbSpaceMemberRepository memberRepository;
    private KbRbacService rbac;
    private KbQuotaService quotaService;
    private SpaceAuditPublisher audit;
    private DocumentRepository documentRepository;
    private KbSpaceProperties properties;
    private KbSpaceService service;

    @BeforeEach
    void setUp() {
        spaceRepository = Mockito.mock(KbSpaceRepository.class);
        memberRepository = Mockito.mock(KbSpaceMemberRepository.class);
        rbac = Mockito.mock(KbRbacService.class);
        quotaService = Mockito.mock(KbQuotaService.class);
        audit = Mockito.mock(SpaceAuditPublisher.class);
        documentRepository = Mockito.mock(DocumentRepository.class);
        properties = new KbSpaceProperties();
        service = new KbSpaceService(spaceRepository, memberRepository, rbac, quotaService, properties,
                audit, documentRepository);
    }

    private KbSpaceEntity space(String kbId, String owner, String status) {
        KbSpaceEntity s = new KbSpaceEntity();
        s.setKbId(kbId);
        s.setName(kbId);
        s.setOwnerId(owner);
        s.setStatus(status);
        s.setCreatedAt(LocalDateTime.now());
        return s;
    }

    @Test
    void createRegistersOwnerAndAudits() {
        when(rbac.newSpaceId("alice")).thenReturn("kb-alice-abc123");
        when(spaceRepository.save(any(KbSpaceEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(memberRepository.countByKbId("kb-alice-abc123")).thenReturn(1L);
        when(quotaService.view("kb-alice-abc123")).thenReturn(Map.of("maxDocuments", 1000));
        Map<String, Object> view = service.create(" 团队空间 ", "说明", "alice", "t-1");
        assertEquals("kb-alice-abc123", view.get("kbId"));
        assertEquals("团队空间", view.get("name"));
        assertEquals("ACTIVE", view.get("status"));
        assertEquals("OWNER", view.get("role"));
        assertEquals(true, view.get("moduleEnabled"));
        verify(rbac).ensureSpace("kb-alice-abc123", "alice", "t-1");
        verify(audit).publish(eq(SpaceAuditEvent.SPACE_CREATED), eq("alice"), eq("t-1"), eq("kb-alice-abc123"),
                eq("OWNER"), eq(" 团队空间 "), anyString());
    }

    @Test
    void createRejectsBlankName() {
        BizException ex = assertThrows(BizException.class, () -> service.create("   ", null, "alice", null));
        assertEquals(ErrorCode.BAD_REQUEST.getCode(), ex.getErrorCode().getCode());
        verify(spaceRepository, never()).save(any(KbSpaceEntity.class));
    }

    @Test
    void listMergesMemberSpacesAndOwnedSpaces() {
        KbSpaceMemberEntity member = new KbSpaceMemberEntity();
        member.setKbId("kb-team");
        member.setUserId("bob");
        member.setRole("EDITOR");
        when(memberRepository.findByUserId("bob")).thenReturn(List.of(member));
        when(spaceRepository.findById("kb-team")).thenReturn(Optional.of(space("kb-team", "alice", "ACTIVE")));
        when(spaceRepository.findById("kb-gone")).thenReturn(Optional.of(space("kb-gone", "bob", "DELETED")));
        when(memberRepository.findByUserId("bob")).thenReturn(List.of(member));
        when(spaceRepository.findByOwnerIdOrderByCreatedAtAsc("bob"))
                .thenReturn(List.of(space("kb-bob", "bob", "ACTIVE"), space("kb-gone", "bob", "DELETED")));
        when(rbac.roleOf("kb-team", "bob")).thenReturn(KbRole.EDITOR);
        when(rbac.roleOf("kb-bob", "bob")).thenReturn(KbRole.OWNER);
        List<Map<String, Object>> list = service.list("bob");
        assertEquals(2, list.size());
        assertEquals("kb-team", list.get(0).get("kbId"));
        assertEquals("EDITOR", list.get(0).get("role"));
        assertEquals("kb-bob", list.get(1).get("kbId"));
    }

    @Test
    void getReturnsViewWithRole() {
        when(rbac.require("kb-a", "bob", KbRole.READER, false, "查看空间", null))
                .thenReturn(space("kb-a", "alice", "ACTIVE"));
        when(rbac.roleOf("kb-a", "bob")).thenReturn(KbRole.READER);
        when(memberRepository.countByKbId("kb-a")).thenReturn(3L);
        Map<String, Object> view = service.get("kb-a", "bob", null);
        assertEquals("READER", view.get("role"));
        assertEquals(3L, view.get("memberCount"));
    }

    @Test
    void updateKeepsUnsetFields() {
        KbSpaceEntity existing = space("kb-a", "alice", "ACTIVE");
        existing.setDescription("旧描述");
        when(rbac.require("kb-a", "alice", KbRole.ADMIN, true, "编辑空间", null)).thenReturn(existing);
        when(spaceRepository.save(any(KbSpaceEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(rbac.roleOf("kb-a", "alice")).thenReturn(KbRole.OWNER);
        Map<String, Object> view = service.update("kb-a", " 新名字 ", null, "alice", null);
        assertEquals("新名字", view.get("name"));
        assertEquals("旧描述", view.get("description"));
        verify(audit).publish(eq(SpaceAuditEvent.SPACE_UPDATED), eq("alice"), any(), eq("kb-a"),
                eq("OWNER"), eq("新名字"), anyString());
    }

    @Test
    void disableThenEnableFlipsStatusAndAudits() {
        KbSpaceEntity existing = space("kb-a", "alice", "ACTIVE");
        when(rbac.require("kb-a", "alice", KbRole.ADMIN, true, "停用空间", null)).thenReturn(existing);
        when(spaceRepository.save(any(KbSpaceEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(rbac.roleOf("kb-a", "alice")).thenReturn(KbRole.OWNER);
        assertEquals("DISABLED", service.disable("kb-a", "alice", null).get("status"));
        verify(audit).publish(eq(SpaceAuditEvent.SPACE_DISABLED), eq("alice"), any(), eq("kb-a"),
                eq("OWNER"), any(), anyString());

        when(rbac.require("kb-a", "alice", KbRole.ADMIN, false, "启用空间", null)).thenReturn(existing);
        Map<String, Object> enabled = service.enable("kb-a", "alice", null);
        assertEquals("ACTIVE", enabled.get("status"));
        verify(audit).publish(eq(SpaceAuditEvent.SPACE_ENABLED), eq("alice"), any(), eq("kb-a"),
                eq("OWNER"), any(), anyString());
    }

    @Test
    void deleteBlockedWhenActiveDocumentsExist() {
        when(rbac.require("kb-a", "alice", KbRole.OWNER, true, "删除空间", null))
                .thenReturn(space("kb-a", "alice", "ACTIVE"));
        when(documentRepository.countByKbIdAndDeletedAtIsNull("kb-a")).thenReturn(4L);
        BizException ex = assertThrows(BizException.class, () -> service.delete("kb-a", "alice", null));
        assertEquals(ErrorCode.SPACE_DELETE_BLOCKED.getCode(), ex.getErrorCode().getCode());
        assertTrue(ex.getMessage().contains("4 篇未删除文档"));
        verify(spaceRepository, never()).save(any(KbSpaceEntity.class));
        verify(audit, never()).publish(eq(SpaceAuditEvent.SPACE_DELETED), any(), any(), any(), any(), any(), any());
    }

    @Test
    void deleteSoftDeletesWhenNoActiveDocuments() {
        KbSpaceEntity existing = space("kb-a", "alice", "ACTIVE");
        when(rbac.require("kb-a", "alice", KbRole.OWNER, true, "删除空间", "t-9")).thenReturn(existing);
        when(documentRepository.countByKbIdAndDeletedAtIsNull("kb-a")).thenReturn(0L);
        when(spaceRepository.save(any(KbSpaceEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        Map<String, Object> view = service.delete("kb-a", "alice", "t-9");
        assertEquals("DELETED", view.get("status"));
        ArgumentCaptor<KbSpaceEntity> captor = ArgumentCaptor.forClass(KbSpaceEntity.class);
        verify(spaceRepository).save(captor.capture());
        assertEquals("alice", captor.getValue().getDeletedBy());
        verify(audit).publish(eq(SpaceAuditEvent.SPACE_DELETED), eq("alice"), eq("t-9"), eq("kb-a"),
                eq("OWNER"), any(), anyString());
    }
}
