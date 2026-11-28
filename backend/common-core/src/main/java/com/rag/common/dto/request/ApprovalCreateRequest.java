package com.rag.common.dto.request;

import lombok.Data;

import java.util.Map;

/**
 * ============================================================================
 * 审批单创建请求（P30：POST /api/approvals）
 * ----------------------------------------------------------------------------
 * 用于工具调用审批与人工复核场景：调用方显式提交一个待审批动作，
 * 审批通过后由审批执行器恢复执行（动作名即工具名）。
 * ============================================================================
 */
@Data
public class ApprovalCreateRequest {

    /** 待审批动作（工具名，如 delete_doc） */
    private String action;

    /** 工具参数 */
    private Map<String, Object> params;

    /** 人类可读操作目标（如 doc#12） */
    private String target;

    /** 申请理由 */
    private String reason;

    /** 关联会话 ID（可选；缺省时由网关注入） */
    private Long sessionId;
}
