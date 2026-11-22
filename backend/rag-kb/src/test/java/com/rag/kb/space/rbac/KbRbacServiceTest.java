package com.rag.kb.space.rbac;

import com.rag.common.BizException;
import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceEntity;
import com.rag.kb.entity.KbSpaceMemberEntity;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.KbSpaceMemberRepository;
import com.rag.kb.repository.KbSpaceRepository;
import com.rag.kb.space.audit.SpaceAuditEvent;
import com.rag.kb.space.audit.SpaceAuditPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 空间 RBAC 服务单测：角色矩阵、生命周期、灰度白名单、成员约束、存量迁移（P19 门禁②④⑤）。
 */
class KbRbacServiceTest {

    private KbSpaceRepository spaceRepository;
    private KbSpaceMemberRepository memberRepository;
    private UserRepository userRepository;
    private SpaceAuditPublisher audit;
    private KbSpaceProperties properties;
    private KbRbacService rbac;

    @BeforeEach
    void setUp() {
        spaceRepository = Mockito.mock(KbSpaceRepository.class);
        memberRepository = Mockito.mock(KbSpaceMemberRepository.class);
        userRepository = Mockito.mock(UserRepository.class);
        audit = Mockito.mock(SpaceAuditPublisher.class);
        properties = new KbSpaceProperties();
        rbac = new KbRbacService(spaceRepository, memberRepository, userRepository, audit, properties);
    }

    private KbSpaceEntity space(String kbId, String owner, String status) {
        KbSpaceEntity s = new KbSpaceEntity();
        s.setKbId(kbId);
        s.setOwnerId(owner);
        s.setName(kbId);
        s.setStatus(status);
        return s;
    }

    private KbSpaceMemberEntity member(String kbId, String userId, String role) {
        KbSpaceMemberEntity m = new KbSpaceMemberEntity();
        m.setKbId(kbId);
        m.setUserId(userId);
        m.setRole(role);
        return m;
    }

    @Test
    void resolveKbIdFallsBackToPersonalSpace() {
        assertEquals("kb-alice", rbac.resolveKbId(null, "alice"));
        assertEquals("kb-alice", rbac.resolveKbId("  ", "alice"));
        assertEquals("kb-team", rbac.resolveKbId(" kb-team ", "alice"));
    }

    @Test
    void roleOfReadsMemberRow() {
        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.of(member("kb-a", "bob", "EDITOR")));
        assertEquals(KbRole.EDITOR, rbac.roleOf("kb-a", "bob"));
    }

    @Test
    void roleOfOwnerLazyMigratesMemberRow() {
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.empty());
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.save(any(KbSpaceMemberEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        assertEquals(KbRole.OWNER, rbac.roleOf("kb-a", "alice"));
        ArgumentCaptor<KbSpaceMemberEntity> captor = ArgumentCaptor.forClass(KbSpaceMemberEntity.class);
        verify(memberRepository).save(captor.capture());
        assertEquals("OWNER", captor.getValue().getRole());
        verify(audit).publish(eq(SpaceAuditEvent.OWNER_MIGRATED), eq("alice"), any(), eq("kb-a"),
                eq("OWNER"), eq("alice"), anyString());
    }

    @Test
    void roleOfPlatformAdminIsAdmin() {
        when(memberRepository.findByKbIdAndUserId("kb-a", "root")).thenReturn(Optional.empty());
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.empty());
        UserEntity admin = new UserEntity();
        admin.setRole("ADMIN");
        when(userRepository.findById("root")).thenReturn(Optional.of(admin));
        assertEquals(KbRole.ADMIN, rbac.roleOf("kb-a", "root"));
    }

    @Test
    void roleOfStrangerIsNull() {
        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.empty());
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(userRepository.findById("bob")).thenReturn(Optional.empty());
        assertNull(rbac.roleOf("kb-a", "bob"));
    }

    @Test
    void requirePassesForSufficientRole() {
        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.of(member("kb-a", "bob", "ADMIN")));
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        KbSpaceEntity result = rbac.require("kb-a", "bob", KbRole.EDITOR, true, "上传", null);
        assertEquals("kb-a", result.getKbId());
        verify(audit, never()).publish(eq(SpaceAuditEvent.SPACE_DENIED), any(), any(), any(), any(), any(), any());
    }

    @Test
    void requireRejectsInsufficientRoleWithAudit() {
        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.of(member("kb-a", "bob", "READER")));
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        KbAccessDeniedException ex = assertThrows(KbAccessDeniedException.class,
                () -> rbac.require("kb-a", "bob", KbRole.EDITOR, true, "上传", null));
        assertTrue(ex.getMessage().contains("角色权限不足"));
        verify(audit).publish(eq(SpaceAuditEvent.SPACE_DENIED), eq("bob"), any(), eq("kb-a"), eq("READER"),
                eq("上传"), anyString());
    }

    @Test
    void requireRejectsWriteOnDisabledSpaceButAllowsRead() {
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "DISABLED")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.of(member("kb-a", "alice", "OWNER")));
        KbAccessDeniedException ex = assertThrows(KbAccessDeniedException.class,
                () -> rbac.require("kb-a", "alice", KbRole.EDITOR, true, "上传", null));
        assertTrue(ex.getMessage().contains("已停用"));
        assertNotNull(rbac.require("kb-a", "alice", KbRole.READER, false, "检索", null));
    }

    @Test
    void requireRejectsReadOnDisabledSpaceWhenReadNotAllowed() {
        properties.setReadAllowedWhenDisabled(false);
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "DISABLED")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.of(member("kb-a", "alice", "OWNER")));
        KbAccessDeniedException ex = assertThrows(KbAccessDeniedException.class,
                () -> rbac.require("kb-a", "alice", KbRole.READER, false, "检索", null));
        assertTrue(ex.getMessage().contains("只读检索已关闭"));
    }

    @Test
    void requireRejectsNacosDisabledSpace() {
        properties.setDisabledSpaces(List.of("kb-a"));
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.of(member("kb-a", "alice", "OWNER")));
        assertThrows(KbAccessDeniedException.class,
                () -> rbac.require("kb-a", "alice", KbRole.EDITOR, true, "上传", null));
    }

    @Test
    void requireRejectsDeletedSpace() {
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "DELETED")));
        KbAccessDeniedException ex = assertThrows(KbAccessDeniedException.class,
                () -> rbac.require("kb-a", "alice", KbRole.READER, false, "查看", null));
        assertTrue(ex.getMessage().contains("已删除"));
    }

    @Test
    void requireRejectsUnknownSpace() {
        when(spaceRepository.findById("kb-x")).thenReturn(Optional.empty());
        KbAccessDeniedException ex = assertThrows(KbAccessDeniedException.class,
                () -> rbac.require("kb-x", "alice", KbRole.READER, false, "查看", null));
        assertTrue(ex.getMessage().contains("不存在"));
    }

    @Test
    void requireFallsBackToLegacyOwnerWhenRbacDisabled() {
        properties.setRbacEnabled(false);
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.empty());
        assertNotNull(rbac.require("kb-a", "alice", KbRole.OWNER, true, "删除", null));
        assertThrows(KbAccessDeniedException.class,
                () -> rbac.require("kb-a", "bob", KbRole.READER, false, "查看", null));
    }

    @Test
    void addMemberRejectsAdminGrantByNonOwner() {
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "admin1")).thenReturn(Optional.of(member("kb-a", "admin1", "ADMIN")));
        KbAccessDeniedException ex = assertThrows(KbAccessDeniedException.class,
                () -> rbac.addMember("kb-a", "bob", "ADMIN", "admin1", null));
        assertTrue(ex.getMessage().contains("仅空间所有者可授予 ADMIN"));
    }

    @Test
    void addMemberRejectsDuplicateAndOwnerRole() {
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.of(member("kb-a", "alice", "OWNER")));
        BizException ownerRole = assertThrows(BizException.class,
                () -> rbac.addMember("kb-a", "bob", "OWNER", "alice", null));
        assertTrue(ownerRole.getMessage().contains("OWNER 由空间创建者唯一持有"));

        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.of(member("kb-a", "bob", "READER")));
        BizException dup = assertThrows(BizException.class,
                () -> rbac.addMember("kb-a", "bob", "EDITOR", "alice", null));
        assertTrue(dup.getMessage().contains("已是空间成员"));
    }

    @Test
    void addMemberPersistsAndAudits() {
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.of(member("kb-a", "alice", "OWNER")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.empty());
        when(memberRepository.save(any(KbSpaceMemberEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        KbSpaceMemberEntity saved = rbac.addMember("kb-a", "bob", "editor", "alice", "t-1");
        assertEquals("EDITOR", saved.getRole());
        assertEquals("alice", saved.getGrantedBy());
        verify(audit).publish(eq(SpaceAuditEvent.MEMBER_ADDED), eq("alice"), eq("t-1"), eq("kb-a"),
                eq("OWNER"), eq("bob"), anyString());
    }

    @Test
    void removeMemberProtectsOwner() {
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.of(member("kb-a", "alice", "OWNER")));
        BizException ex = assertThrows(BizException.class, () -> rbac.removeMember("kb-a", "alice", "alice", null));
        assertTrue(ex.getMessage().contains("所有者不可移除"));
        verify(memberRepository, never()).deleteByKbIdAndUserId(anyString(), anyString());
    }

    @Test
    void changeRoleProtectsOwnerAndPersists() {
        when(spaceRepository.findById("kb-a")).thenReturn(Optional.of(space("kb-a", "alice", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.of(member("kb-a", "alice", "OWNER")));
        BizException ex = assertThrows(BizException.class,
                () -> rbac.changeRole("kb-a", "alice", "READER", "alice", null));
        assertTrue(ex.getMessage().contains("所有者角色不可变更"));

        when(memberRepository.findByKbIdAndUserId("kb-a", "bob")).thenReturn(Optional.of(member("kb-a", "bob", "READER")));
        when(memberRepository.save(any(KbSpaceMemberEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        KbSpaceMemberEntity changed = rbac.changeRole("kb-a", "bob", "EDITOR", "alice", null);
        assertEquals("EDITOR", changed.getRole());
        verify(audit).publish(eq(SpaceAuditEvent.ROLE_CHANGED), eq("alice"), any(), eq("kb-a"), eq("OWNER"),
                eq("bob"), anyString());
    }

    @Test
    void migrateOwnerMembersBackfillsMissingRows() {
        when(spaceRepository.findAll()).thenReturn(List.of(space("kb-a", "alice", "ACTIVE"), space("kb-b", "bob", "ACTIVE")));
        when(memberRepository.findByKbIdAndUserId("kb-a", "alice")).thenReturn(Optional.empty());
        when(memberRepository.findByKbIdAndUserId("kb-b", "bob")).thenReturn(Optional.of(member("kb-b", "bob", "OWNER")));
        when(memberRepository.save(any(KbSpaceMemberEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        assertEquals(1, rbac.migrateOwnerMembers());
        verify(memberRepository).save(any(KbSpaceMemberEntity.class));
    }

    @Test
    void newSpaceIdIsNamespacedAndSanitised() {
        String kbId = rbac.newSpaceId("alice@corp");
        assertTrue(kbId.startsWith("kb-alice_corp-"));
        assertEquals(6, kbId.substring(kbId.lastIndexOf('-') + 1).length());
    }

    @Test
    void ensureSpaceCreatesPersonalSpaceOnly() {
        when(spaceRepository.findById("kb-alice")).thenReturn(Optional.empty());
        when(spaceRepository.save(any(KbSpaceEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(memberRepository.findByKbIdAndUserId("kb-alice", "alice")).thenReturn(Optional.empty());
        when(memberRepository.save(any(KbSpaceMemberEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        assertEquals("kb-alice", rbac.ensureSpace(null, "alice", null).getKbId());
        assertThrows(BizException.class, () -> rbac.ensureSpace("kb-other", "alice", null));
    }
}
