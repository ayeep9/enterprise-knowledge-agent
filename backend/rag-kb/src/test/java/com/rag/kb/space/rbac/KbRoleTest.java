package com.rag.kb.space.rbac;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 角色矩阵枚举单测（P19 门禁②的基础）。
 */
class KbRoleTest {

    @Test
    void levelOrderIsOwnerAdminEditorReader() {
        assertEquals(4, KbRole.OWNER.level());
        assertEquals(3, KbRole.ADMIN.level());
        assertEquals(2, KbRole.EDITOR.level());
        assertEquals(1, KbRole.READER.level());
    }

    @Test
    void atLeastHonoursHierarchy() {
        assertTrue(KbRole.OWNER.atLeast(KbRole.ADMIN));
        assertTrue(KbRole.ADMIN.atLeast(KbRole.EDITOR));
        assertTrue(KbRole.EDITOR.atLeast(KbRole.READER));
        assertTrue(KbRole.READER.atLeast(KbRole.READER));
        assertFalse(KbRole.READER.atLeast(KbRole.EDITOR));
        assertFalse(KbRole.EDITOR.atLeast(KbRole.ADMIN));
        assertFalse(KbRole.ADMIN.atLeast(KbRole.OWNER));
    }

    @Test
    void fromIsCaseInsensitiveAndTrims() {
        assertEquals(KbRole.ADMIN, KbRole.from(" admin "));
        assertEquals(KbRole.OWNER, KbRole.from("OWNER"));
    }

    @Test
    void fromReturnsNullForUnknownOrBlank() {
        assertNull(KbRole.from("GUEST"));
        assertNull(KbRole.from(""));
        assertNull(KbRole.from(null));
    }

    @Test
    void canManageMembersOnlyOwnerAndAdmin() {
        assertTrue(KbRole.OWNER.canManageMembers());
        assertTrue(KbRole.ADMIN.canManageMembers());
        assertFalse(KbRole.EDITOR.canManageMembers());
        assertFalse(KbRole.READER.canManageMembers());
    }

    @Test
    void atLeastRejectsNullRequirement() {
        assertFalse(KbRole.OWNER.atLeast(null));
    }
}
