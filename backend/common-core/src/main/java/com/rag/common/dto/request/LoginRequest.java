package com.rag.common.dto.request;

import lombok.Data;

/**
 * ============================================================================
 * 登录请求（P1 项1：POST /api/auth/login；R2 阶段B-B1：password 必填）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：{userId, password}；R2-B1 起 password 必填 + BCrypt 校验。
 * 生产推荐写法（Prod）：加验证码、登录失败限流；传输强制 HTTPS。
 */
@Data
public class LoginRequest {

    /** 登录名（alice / bob，DataSeeder 种子用户） */
    private String userId;

    /** 登录密码（R2-B1 起**必填**，缺失 → BAD_REQUEST；种子用户默认演示密码 rag123456） */
    private String password;
}
