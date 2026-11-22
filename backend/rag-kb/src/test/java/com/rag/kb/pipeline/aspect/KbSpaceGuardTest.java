package com.rag.kb.pipeline.aspect;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.entity.KbSpaceEntity;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.KbSpaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P17 导入权限切面单测（门禁④）：空间归属、个人默认空间、管理员放行、越权审计。
 */
class KbSpaceGuardTest {

    private KbSpaceRepository spaceRepository;
    private UserRepository userRepository;
    private ImportAuditPublisher audit;
    private KbSpaceGuard guard;

    @BeforeEach
    void setUp() {
        spaceRepository = mock(KbSpaceRepository.class);
        userRepository = mock(UserRepository.class);
        audit = mock(ImportAuditPublisher.class);
        guard = new KbSpaceGuard(spaceRepository, userRepository, audit);
    }

    private KbSpaceEntity space(String kbId, String owner) {
        KbSpaceEntity s = new KbSpaceEntity();
        s.setKbId(kbId);
        s.setName(kbId);
        s.setOwnerId(owner);
        return s;
    }

    private void userRole(String userId, String role) {
        UserEntity u = new UserEntity();
        u.setUserId(userId);
        u.setRole(role);
        when(userRepository.findById(userId)).thenReturn(Optional.of(u));
    }

    @Test
    @DisplayName("kbId 为空回落到个人默认空间 kb-{user}")
    void resolveKbIdDefaultsToPersonal() {
        assertEquals("kb-alice", guard.resolveKbId(null, "alice"));
        assertEquals("kb-alice", guard.resolveKbId("  ", "alice"));
        assertEquals("team-1", guard.resolveKbId(" team-1 ", "alice"));
    }

    @Test
    @DisplayName("个人默认空间不存在时自动创建（owner=当前用户）")
    void ensureAccessCreatesPersonalSpace() {
        when(spaceRepository.findById("kb-alice")).thenReturn(Optional.empty());
        when(spaceRepository.save(any(KbSpaceEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        KbSpaceEntity space = guard.ensureAccess(null, "alice", "trace-1");

        assertEquals("kb-alice", space.getKbId());
        assertEquals("alice", space.getOwnerId());
        verify(spaceRepository).save(any(KbSpaceEntity.class));
    }

    @Test
    @DisplayName("他人空间且非管理员 → 403（KbAccessDeniedException）+ 审计 DENIED")
    void denyOthersSpace() {
        when(spaceRepository.findById("kb-bob")).thenReturn(Optional.of(space("kb-bob", "bob")));
        when(userRepository.findById("alice")).thenReturn(Optional.of(memberUser()));

        assertThrows(KbAccessDeniedException.class, () -> guard.ensureAccess("kb-bob", "alice", "trace-2"));

        ArgumentCaptor<ImportAuditStatus> captor = ArgumentCaptor.forClass(ImportAuditStatus.class);
        verify(audit).publish(captor.capture(), eq("alice"), eq("trace-2"), isNull(), eq("kb-bob"),
                anyString(), anyLong());
        assertEquals(ImportAuditStatus.DENIED, captor.getValue());
        verify(spaceRepository, never()).save(any(KbSpaceEntity.class));
    }

    @Test
    @DisplayName("不存在的公共空间不能被抢占（非个人默认空间直接拒绝）")
    void denyUnknownNonPersonalSpace() {
        when(spaceRepository.findById("team-x")).thenReturn(Optional.empty());
        assertThrows(KbAccessDeniedException.class, () -> guard.ensureAccess("team-x", "alice", "t"));
    }

    @Test
    @DisplayName("空间所有者放行，不产生审计")
    void ownerAllowed() {
        when(spaceRepository.findById("kb-alice")).thenReturn(Optional.of(space("kb-alice", "alice")));
        KbSpaceEntity space = guard.ensureAccess("kb-alice", "alice", "t");
        assertEquals("alice", space.getOwnerId());
        verify(audit, never()).publish(any(), anyString(), any(), any(), any(), anyString(), anyLong());
    }

    @Test
    @DisplayName("管理员可访问他人空间")
    void adminAllowed() {
        when(spaceRepository.findById("kb-bob")).thenReturn(Optional.of(space("kb-bob", "bob")));
        userRole("root", "ADMIN");
        assertTrue(guard.isAdmin("root"));
        assertEquals("bob", guard.ensureAccess("kb-bob", "root", "t").getOwnerId());
    }

    @Test
    @DisplayName("任务归属校验：非 owner 非管理员 → 拒绝并写 DENIED 审计")
    void ensureTaskOwnerDenied() {
        when(userRepository.findById("alice")).thenReturn(Optional.of(memberUser()));
        assertThrows(KbAccessDeniedException.class,
                () -> guard.ensureTaskOwner("bob", "alice", "t", 9L, "kb-bob"));
        verify(audit).publish(eq(ImportAuditStatus.DENIED), eq("alice"), eq("t"), eq(9L), eq("kb-bob"),
                anyString(), anyLong());
    }

    @Test
    @DisplayName("任务归属校验：owner 本人放行")
    void ensureTaskOwnerAllowed() {
        guard.ensureTaskOwner("alice", "alice", "t", 9L, "kb-alice");
        verify(userRepository, never()).findById(anyString());
    }

    private UserEntity memberUser() {
        UserEntity u = new UserEntity();
        u.setUserId("alice");
        u.setRole("MEMBER");
        return u;
    }
}
