package com.rag.kb.space.rbac;

/**
 * ============================================================================
 * 知识库空间角色 KbRole（P19）
 * ----------------------------------------------------------------------------
 * 四级角色，权限逐级包含（level 越大权限越高）：
 *   OWNER(4)  全权：删空间、管理成员、配额、导入/删除/快照
 *   ADMIN(3)  成员管理、导入/删除/快照、回收站管理，不可删除空间
 *   EDITOR(2) 上传、修改文档、版本快照，不可删文档、不可管理成员
 *   READER(1) 仅检索、查看文档
 * 平台管理员（users.role=ADMIN）不是空间成员时按 ADMIN 处理，不等同 OWNER。
 * ============================================================================
 */
public enum KbRole {

    /** 空间所有者。 */
    OWNER(4),
    /** 空间管理员。 */
    ADMIN(3),
    /** 编辑者。 */
    EDITOR(2),
    /** 只读者。 */
    READER(1);

    private final int level;

    KbRole(int level) {
        this.level = level;
    }

    /**
     * 权限等级。
     *
     * @return 等级（越大越高）
     */
    public int level() {
        return level;
    }

    /**
     * 是否满足最低角色要求。
     *
     * @param required 最低角色
     * @return true=满足
     */
    public boolean atLeast(KbRole required) {
        return required != null && level >= required.level;
    }

    /**
     * 解析角色名（大小写不敏感），非法值返回 null。
     *
     * @param raw 原始值
     * @return 角色或 null
     */
    public static KbRole from(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 是否可管理成员（OWNER/ADMIN）。
     *
     * @return true=可管理
     */
    public boolean canManageMembers() {
        return this == OWNER || this == ADMIN;
    }
}
