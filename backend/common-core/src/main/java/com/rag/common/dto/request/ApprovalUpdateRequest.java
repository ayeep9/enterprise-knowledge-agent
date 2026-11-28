package com.rag.common.dto.request;

import lombok.Data;

import java.util.Map;

/**
 * 审批单更新请求（P30）：仅 PENDING 状态允许申请人修改理由/参数。
 */
@Data
public class ApprovalUpdateRequest {

    /** 新理由（为空不修改） */
    private String reason;

    /** 新参数（为空不修改） */
    private Map<String, Object> params;
}
