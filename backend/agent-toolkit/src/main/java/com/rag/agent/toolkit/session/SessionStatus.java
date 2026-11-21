package com.rag.agent.toolkit.session;

/**
 * 会话状态（P13）。
 *
 * ACTIVE   : 活跃，可读写；
 * ARCHIVED : 已归档，只读（不可追加消息，仍可读取快照）；
 * EXPIRED  : 已过期（TTL 淘汰标记），不可读写；
 * DELETED  : 已软删除，不可读写，等待物理清理。
 */
public enum SessionStatus {

    /** 活跃会话。 */
    ACTIVE,

    /** 已归档会话（只读）。 */
    ARCHIVED,

    /** 已过期会话（TTL 淘汰）。 */
    EXPIRED,

    /** 已软删除会话。 */
    DELETED
}
