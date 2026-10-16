package com.rag.gateway.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 认证配置属性（P1 项1：身份认证收敛，rag.auth.*；R2 阶段B 扩展设备绑定/滑动续期）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：
 *   - 登录态 = 随机 token（SecureRandom 32B hex），存 Redis（值为结构化 JSON：
 *     userId/deviceFingerprint/loginIp/issuedAt/ttlSeconds/pwdEpoch）；
 * 生产推荐写法（Prod）：
 *   - 替换为 JWT（RS256 签名 + 短 access token + 刷新 token），
 *     Redis 仅用于服务端登出黑名单/踢人，不再承担会话存储。
 */
@Data
@ConfigurationProperties(prefix = "rag.auth")
public class AuthProperties {

    /** token 在 Redis 的 key 前缀：完整 key = {prefix}{token} */
    private String tokenKeyPrefix = "auth:token:";

    /** token TTL（小时），演示 24h；生产推荐 access token 2h + refresh token 7d */
    private int tokenTtlHours = 24;

    /**
     * R2 阶段B-B1：种子用户（alice/bob）的演示默认密码明文，仅用于 DataSeeder 启动 backfill
     * 其 BCrypt 哈希。生产推荐写法：不在配置里写死初始密码，走「首次登录强制改密」流程。
     */
    private String seedDemoPassword = "rag123456";

    /**
     * R2 阶段B-B2：IP 漂移严格开关。
     * false（演示默认）：resolve 时发现请求 IP 与签发时 loginIp 不一致，仅打 warn 告警日志、
     *   仍然放行——因为演示环境常经 NAT / 家庭出口 IP 漂移，严格拦截会误伤正常用户；
     * true（生产推荐，固定办公网/VPN）：IP 不一致直接拒绝（TOKEN_DEVICE_MISMATCH）。
     * 说明：设备指纹是「强绑定」，不一致即拒绝；IP 是「弱绑定」，默认只告警——
     *   理由见 docs/prod-p4b.md（IP 可被 NAT/代理共享，强绑误杀率高）。
     */
    private boolean ipStrict = false;

    /**
     * R2 阶段B-B3：滑动续期总开关。
     * true（默认）：resolve 成功时，若剩余 TTL 低于 slidingRenewalThresholdSeconds，
     *   则把该 token 的 TTL 重置为满额 tokenTtlHours（活跃会话不过期）；
     * false：关闭滑动，token 到期即失效，必须重新登录。
     * 生产推荐：开启滑动续期但配合「闲置 N 天强制下线」审计；高敏系统建议缩短满额 TTL。
     */
    private boolean slidingRenewalEnabled = true;

    /**
     * R2 阶段B-B3：滑动续期阈值（秒）。剩余 TTL < 此值才续期。
     * 默认 6h（21600s）：24h token 在最后 6h 内的一次有效访问会把寿命续回 24h。
     */
    private long slidingRenewalThresholdSeconds = 6 * 3600L;

    /** 「改密纪元」在 Redis 的 key 前缀：完整 key = {prefix}{userId}，值为已发 token 必须匹配的纪元号 */
    private String tokenEpochKeyPrefix = "auth:epoch:";
}
