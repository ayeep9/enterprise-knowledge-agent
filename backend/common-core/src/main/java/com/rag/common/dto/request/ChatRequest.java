package com.rag.common.dto.request;

import lombok.Data;

/**
 * 问答请求（契约 §6：POST /api/chat { sessionId, message }）。
 */
@Data
public class ChatRequest {

    /** 会话 ID */
    private Long sessionId;

    /** 用户问题 */
    private String message;
}
