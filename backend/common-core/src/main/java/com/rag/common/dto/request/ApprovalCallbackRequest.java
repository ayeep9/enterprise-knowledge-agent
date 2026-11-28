package com.rag.common.dto.request;

import lombok.Data;

/**
 * 审批回调请求（P30）：外部审批系统/人工复核完成后回调网关。
 */
@Data
public class ApprovalCallbackRequest {

    /** 决议：APPROVED / REJECTED */
    private String decision;

    /** 回调备注（拒绝理由或批准说明） */
    private String comment;

    /** 外部回调凭证（可选，演示版仅审计留痕，不做签名校验） */
    private String callbackToken;
}
