package com.rag.common.dto.response;

import com.rag.common.entity.ChatMessageEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 消息 DTO（契约 §6：/api/sessions/{id}/messages 返回结构）。
 */
@Data
public class MessageDTO {

    /** 消息 ID */
    private Long messageId;

    /** 角色 user/assistant */
    private String role;

    /** 正文 */
    private String content;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /**
     * 从实体构建。
     *
     * @param e 消息实体
     * @return DTO
     */
    public static MessageDTO from(ChatMessageEntity e) {
        MessageDTO d = new MessageDTO();
        d.setMessageId(e.getMessageId());
        d.setRole(e.getRole());
        d.setContent(e.getContent());
        d.setCreatedAt(e.getCreatedAt());
        return d;
    }
}
