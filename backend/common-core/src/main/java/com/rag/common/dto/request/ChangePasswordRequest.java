package com.rag.common.dto.request;

import lombok.Data;

/**
 * ============================================================================
 * 修改密码请求（R2 阶段B-B1 可选演示端点：POST /api/auth/change-password）
 * ----------------------------------------------------------------------------
 * 需要携带合法 X-Auth-Token（连同 X-Device-Fingerprint，若登录时绑定了设备）。
 * 改密成功后该用户所有已发 token 即刻失效（改密纪元 +1），需重新登录。
 */
@Data
public class ChangePasswordRequest {

    /** 旧密码（BCrypt 校验） */
    private String oldPassword;

    /** 新密码（演示最小长度 8；生产接复杂度策略） */
    private String newPassword;
}
