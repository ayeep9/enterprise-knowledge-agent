package com.rag.agent.toolkit.session;

import java.time.LocalDateTime;

/**
 * 会话业务对象 SessionBO（P13）：实体 → 业务层，禁止 Controller 直连实体。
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
 * @param deletedAt       删除时间
 */
public record SessionBO(Long id, String userId, String title, String status, int messageCount,
                        int charCount, int compressedCount, int compressCount, LocalDateTime createdAt,
                        LocalDateTime updatedAt, LocalDateTime expireAt, boolean deleted,
                        LocalDateTime deletedAt) {

    /**
     * 实体 → BO。
     *
     * @param e 实体
     * @return BO
     */
    public static SessionBO from(SessionEntity e) {
        return new SessionBO(e.getId(), e.getUserId(), e.getTitle(),
                e.getStatus() == null ? null : e.getStatus().name(), e.getMessageCount(),
                e.getCharCount(), e.getCompressedCount(), e.getCompressCount(), e.getCreatedAt(),
                e.getUpdatedAt(), e.getExpireAt(), e.isDeleted(), e.getDeletedAt());
    }
}
