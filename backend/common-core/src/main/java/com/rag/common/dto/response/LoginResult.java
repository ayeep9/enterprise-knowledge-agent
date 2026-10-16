package com.rag.common.dto.response;

/**
 * 登录响应（P1 项1：/api/auth/login 返回）。
 *
 * @param token       认证令牌（后续请求放 X-Auth-Token 头）
 * @param userId       用户 ID
 * @param displayName  展示名
 */
public record LoginResult(String token, String userId, String displayName) {
}
