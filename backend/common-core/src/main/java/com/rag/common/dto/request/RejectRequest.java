package com.rag.common.dto.request;

import lombok.Data;

/**
 * 审批拒绝请求（P1 项1 变更：POST /api/approvals/{id}/reject，body {reason}）。
 * ----------------------------------------------------------------------------
 * P1 变更：userId 字段 @Deprecated 保留仅为兼容老客户端 JSON 反序列化，
 * 服务端一律忽略 —— 审批人取认证上下文（UserContext）。
 */
@Data
public class RejectRequest {

    /**
     * @deprecated P1 项1：审批人取认证上下文，此字段不再生效（保留仅防老客户端反序列化报错）。
     */
    @Deprecated
    private String userId;

    /** 拒绝理由（必填，写入会话 assistant 消息） */
    private String reason;
}
