package com.rag.common.dto.response;

import com.rag.common.entity.SessionEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话 DTO（契约 §6：/api/sessions 返回结构）。
 */
@Data
public class SessionDTO {

    /** 会话 ID */
    private Long sessionId;

    /** 标题 */
    private String title;

    /** 所属用户 */
    private String userId;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /**
     * 从实体构建。
     *
     * @param e 会话实体
     * @return DTO
     */
    public static SessionDTO from(SessionEntity e) {
        SessionDTO d = new SessionDTO();
        d.setSessionId(e.getSessionId());
        d.setTitle(e.getTitle());
        d.setUserId(e.getUserId());
        d.setCreatedAt(e.getCreatedAt());
        return d;
    }
}
