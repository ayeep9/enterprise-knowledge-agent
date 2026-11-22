package com.rag.kb.space.audit;

/**
 * ============================================================================
 * 空间审计事件 SpaceAuditEvent（P19，落 agent_tool_audit.error_type）
 * ----------------------------------------------------------------------------
 * ok=true 为成功事件（成功审计），ok=false 为拒绝/超限事件（失败审计）。
 * ============================================================================
 */
public enum SpaceAuditEvent {

    /** 空间创建。 */
    SPACE_CREATED(true),
    /** 空间信息修改。 */
    SPACE_UPDATED(true),
    /** 空间停用。 */
    SPACE_DISABLED(true),
    /** 空间启用。 */
    SPACE_ENABLED(true),
    /** 空间软删除。 */
    SPACE_DELETED(true),
    /** 成员新增。 */
    MEMBER_ADDED(true),
    /** 成员移除。 */
    MEMBER_REMOVED(true),
    /** 角色变更。 */
    ROLE_CHANGED(true),
    /** 配额修改。 */
    QUOTA_UPDATED(true),
    /** 配额超限拦截。 */
    QUOTA_EXCEEDED(false),
    /** 越权/停用拦截。 */
    SPACE_DENIED(false),
    /** 存量 owner 迁移为 OWNER。 */
    OWNER_MIGRATED(true);

    private final boolean ok;

    SpaceAuditEvent(boolean ok) {
        this.ok = ok;
    }

    /**
     * 是否成功事件。
     *
     * @return true=成功
     */
    public boolean ok() {
        return ok;
    }
}
