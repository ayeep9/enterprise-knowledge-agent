package com.rag.agent.toolkit.session;

import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 会话视图 SessionVO（P13）：会话元信息 + 可选消息快照。
 *
 * @param id              会话 ID
 * @param userId          归属用户
 * @param title           标题
 * @param status          状态
 * @param messageCount    消息行数
 * @param charCount       未压缩字符数
 * @param compressedCount 已折叠行数
 * @param compressCount   压缩成功次数
 * @param createdAt       创建时间
 * @param updatedAt       最后活跃时间
 * @param expireAt        过期时间
 * @param deleted         软删除标记
 * @param messages        消息快照（可为空列表）
 */
public record SessionVO(Long id, String userId, String title, String status, int messageCount,
                        int charCount, int compressedCount, int compressCount, String createdAt,
                        String updatedAt, String expireAt, boolean deleted,
                        List<SessionMessageVO> messages) {

    /** 时间格式化（接口稳定输出）。 */
    public static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * BO + 消息 → VO。
     *
     * @param bo       会话 BO
     * @param messages 消息快照
     * @return 视图
     */
    public static SessionVO from(SessionBO bo, List<SessionMessageVO> messages) {
        return new SessionVO(bo.id(), bo.userId(), bo.title(), bo.status(), bo.messageCount(), bo.charCount(),
                bo.compressedCount(), bo.compressCount(), format(bo.createdAt()), format(bo.updatedAt()),
                format(bo.expireAt()), bo.deleted(), messages == null ? List.of() : messages);
    }

    /**
     * 仅元信息。
     *
     * @param bo 会话 BO
     * @return 视图
     */
    public static SessionVO from(SessionBO bo) {
        return from(bo, List.of());
    }

    private static String format(java.time.LocalDateTime time) {
        return time == null ? null : TIME_FORMAT.format(time);
    }
}
