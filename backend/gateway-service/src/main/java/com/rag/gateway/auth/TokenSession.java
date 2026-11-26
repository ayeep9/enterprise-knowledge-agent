package com.rag.gateway.auth;

/**
 * ============================================================================
 * Redis 中 token 的结构化会话值（R2 阶段B-B2）
 * ----------------------------------------------------------------------------
 * 取代旧版「value=纯 userId」：login 时序列化为 JSON 存 Redis
 * （key=auth:token:{token}），resolve 时反序列化并逐项校验。
 *
 * @param userId            用户 ID（登录名）
 * @param deviceFingerprint 登录时请求头 X-Device-Fingerprint 的值；可空——空表示签发时未采集指纹，
 *                          resolve 不做强绑定（见 {@link AuthService} 注释）
 * @param loginIp           登录时客户端 IP（X-Forwarded-For 首跳优先，否则 remoteAddr）
 * @param issuedAt          签发时刻 epoch millis
 * @param ttlSeconds        签发时的满额 TTL（秒），滑动续期据此重置
 * @param pwdEpoch          签发时的「密码纪元」：改密后纪元号 +1，旧 token 即刻失效（无黑名单方案）
 * @param tenantId          P30 租户 ID；老 token 该字段为 null，解析时回退默认租户
 */
public record TokenSession(String userId,
                           String deviceFingerprint,
                           String loginIp,
                           long issuedAt,
                           long ttlSeconds,
                           long pwdEpoch,
                           String tenantId) {
}
