package com.rag.common.dto.request;

import lombok.Data;

/**
 * 创建会话请求（P1 项1 变更：POST /api/sessions { title? }）。
 * ----------------------------------------------------------------------------
 * P1 变更：userId 字段已移除 —— 会话归属只能来自认证上下文（X-Auth-Token /
 * @Deprecated X-User-Id），请求体不再接受客户端指定的 userId（防止冒名）。
 */
@Data
public class CreateSessionRequest {

    /** 会话标题（可选；缺省「新会话」） */
    private String title;
}
