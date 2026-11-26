package com.rag.gateway.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.gateway.config.AuthProperties;
import com.rag.common.dto.response.LoginResult;
import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/**
 * ============================================================================
 * 认证服务 AuthService（P1 项1：演示登录态；R2 阶段B 观察#2：B1/B2/B3 认证增强）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：
 *   - login：必填 userId + password，BCrypt 校验 users.password_hash；生成 32 字节
 *     SecureRandom token，Redis value 为结构化 {@link TokenSession} JSON（含设备指纹/IP/纪元）；
 *   - resolve：校验 token 存在 → 改密纪元 → 设备指纹强绑定（不一致即拒）→ IP 弱绑定
 *     （默认仅告警，ip-strict=true 才拒）→ 滑动续期；
 *   - logout：删 Redis key（服务端会话天然即时失效，无需黑名单）。
 * 生产推荐写法（Prod）：
 *   - 换 JWT/OAuth2 Resource Server，Redis 仅做黑名单；登录加限流/图形验证码；
 *   - BCrypt cost 按 CPU 评估上调（默认 10）；XFF 仅在受信代理后解析。
 */
@Slf4j
@Service
public class AuthService {

    /** 用户表（校验登录名存在 + 取 BCrypt 哈希） */
    private final UserRepository userRepo;

    /** Redis（token → TokenSession JSON；token 纪元） */
    private final StringRedisTemplate redis;

    /** 认证配置（key 前缀 / TTL / IP 严格 / 滑动续期） */
    private final AuthProperties props;

    /** BCrypt 密码编码器（spring-security-crypto 6.5.1，仅用哈希工具，未引入完整安全过滤链） */
    private final PasswordEncoder passwordEncoder;

    /** Redis 结构化 token JSON 序列化 */
    private final ObjectMapper objectMapper;

    /** 密码学安全随机数生成器（token 来源；SecureRandom 线程安全，全局复用） */
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * 计时侧信道抹平用的「哑 BCrypt 哈希」：用户不存在时也做一次 matches，
     * 使「用户不存在」与「密码错误」的响应耗时接近，避免按耗时枚举账号。
     * 类加载时算一次即可（BCrypt ~100ms 仅发生一次）。
     */
    private static final String DUMMY_BCRYPT_HASH =
            new BCryptPasswordEncoder().encode("rag-agent-non-existent-user-timing-equalizer");

    /**
     * Spring 构造注入。
     *
     * @param userRepo       用户仓库
     * @param redis          StringRedisTemplate
     * @param props          认证配置
     * @param passwordEncoder BCrypt 编码器
     * @param objectMapper   JSON 序列化
     */
    public AuthService(UserRepository userRepo, StringRedisTemplate redis, AuthProperties props,
                       PasswordEncoder passwordEncoder, ObjectMapper objectMapper) {
        this.userRepo = userRepo;
        this.redis = redis;
        this.props = props;
        this.passwordEncoder = passwordEncoder;
        this.objectMapper = objectMapper;
    }

    /**
     * 登录（R2-B1：必填密码 + BCrypt 校验；R2-B2：绑定设备指纹与登录 IP）。
     *
     * @param userId   登录名
     * @param password 登录密码（必填，缺失 → BAD_REQUEST）
     * @param deviceFingerprint 请求头 X-Device-Fingerprint（可空；空=不绑定设备）
     * @param clientIp   客户端 IP（{@link #clientIp(HttpServletRequest)} 解析）
     * @return {token, userId, displayName}
     */
    public LoginResult login(String userId, String password, String deviceFingerprint, String clientIp) {
        // 1) 参数必填校验（演示代码：缺失密码此前被忽略；R2-B1 起 password 必填）
        if (userId == null || userId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "userId 不能为空");
        }
        if (password == null || password.isBlank()) {
            // 参数错误业务码：password 为必填，不能凭缺省登录
            throw new BizException(ErrorCode.BAD_REQUEST, "password 不能为空");
        }
        String trimmedUserId = userId.trim();

        // 2) 查用户；用户不存在 与 密码错误 返回同一个 code（AUTH_FAILED），不泄露账号是否存在
        UserEntity user = userRepo.findAnyTenantById(trimmedUserId).orElse(null);
        if (user == null) {
            // 仍做一次 BCrypt.matches 抹平计时差异（见 DUMMY_BCRYPT_HASH 注释）
            passwordEncoder.matches(password, DUMMY_BCRYPT_HASH);
            log.warn("[AuthService] 登录失败：用户不存在或密码错误 userId={}", trimmedUserId);
            throw new BizException(ErrorCode.AUTH_FAILED);
        }

        // 3) 用户存在但从未设置密码 → PASSWORD_NOT_SET（请先设置密码）
        String hash = user.getPasswordHash();
        if (hash == null || hash.isBlank()) {
            throw new BizException(ErrorCode.PASSWORD_NOT_SET, user.getUserId());
        }

        // 4) BCrypt 校验密码；失败统一 AUTH_FAILED（不泄露账号存在性）
        if (!passwordEncoder.matches(password, hash)) {
            log.warn("[AuthService] 登录失败：密码错误 userId={}", user.getUserId());
            throw new BizException(ErrorCode.AUTH_FAILED);
        }

        // 5) 生成 32 字节随机 token（hex 64 字符），碰撞概率可忽略
        byte[] rnd = new byte[32];
        secureRandom.nextBytes(rnd);
        String token = HexFormat.of().formatHex(rnd);

        // 6) 结构化会话落 Redis（R2-B2：userId + 设备指纹 + IP + 签发时刻 + TTL + 改密纪元）
        long ttlSeconds = props.getTokenTtlHours() * 3600L;
        long epoch = readEpoch(user.getUserId());
        TokenSession session = new TokenSession(
                user.getUserId(),
                blankToNull(deviceFingerprint),
                clientIp,
                System.currentTimeMillis(),
                ttlSeconds,
                epoch,
                user.getTenantId());
        String key = props.getTokenKeyPrefix() + token;
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(session), Duration.ofSeconds(ttlSeconds));
        } catch (JsonProcessingException e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "token 会话序列化失败");
        }

        log.info("[AuthService] 登录成功 userId={}, ttlHours={}, boundDevice={}, loginIp={}",
                user.getUserId(), props.getTokenTtlHours(), session.deviceFingerprint() != null, clientIp);
        return new LoginResult(token, user.getUserId(), user.getDisplayName());
    }

    /**
     * 改密（R2-B1 可选演示端点）：校验旧密码 → 写新 BCrypt 哈希 → 纪元 +1 使旧 token 即刻失效。
     *
     * @param token          当前 X-Auth-Token
     * @param oldPassword     旧密码（BCrypt 校验）
     * @param newPassword     新密码（演示最小长度 8；生产接密码强度策略）
     * @param deviceFingerprint 当前请求设备指纹（复用 resolve 校验）
     * @param clientIp        当前请求 IP
     */
    public void changePassword(String token, String oldPassword, String newPassword,
                               String deviceFingerprint, String clientIp) {
        // 先经完整 resolve（含设备/IP/纪元校验），保证是合法会话在改密
        String userId = resolveUserId(token, deviceFingerprint, clientIp);
        if (newPassword == null || newPassword.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "newPassword 不能为空");
        }
        if (newPassword.length() < 8) {
            // 演示代码：最小长度 8；生产推荐写法：复杂度策略（大小写+数字+符号）
            throw new BizException(ErrorCode.BAD_REQUEST, "newPassword 长度至少 8 位");
        }
        UserEntity user = userRepo.findById(userId)
                .orElseThrow(() -> new BizException(ErrorCode.UNAUTHORIZED, "用户已不存在: " + userId));
        String existingHash = user.getPasswordHash();
        if (existingHash == null || existingHash.isBlank()) {
            throw new BizException(ErrorCode.PASSWORD_NOT_SET, userId);
        }
        if (!passwordEncoder.matches(oldPassword == null ? "" : oldPassword, existingHash)) {
            // 改密时旧密码错误：同样不泄露额外信息
            throw new BizException(ErrorCode.AUTH_FAILED, "oldPassword");
        }
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepo.save(user);
        // 纪元 +1：该用户此前签发的所有 token（含本次这把）在下次 resolve 时即刻失效，
        // 等价于「全端登出」——这就是不引入独立黑名单的服务端方案。
        long newEpoch = readEpoch(userId) + 1;
        redis.opsForValue().set(props.getTokenEpochKeyPrefix() + userId, String.valueOf(newEpoch));
        log.info("[AuthService] 改密成功 userId={}, pwdEpoch={}→{}，旧 token 全部失效", userId, newEpoch - 1, newEpoch);
    }

    /**
     * 按 token 解析用户 ID（UserContextFilter / /me / change-password 调用）。
     * R2-B2/B3：结构化会话校验 + 设备/IP 绑定 + 滑动续期。
     *
     * @param token             X-Auth-Token 头值
     * @param deviceFingerprint 当前请求 X-Device-Fingerprint（可空）
     * @param clientIp          当前请求 IP
     * @return 结构化会话（含 tenantId）
     * @throws BizException TOKEN_INVALID/TOKEN_EXPIRED/TOKEN_DEVICE_MISMATCH
     */
    public TokenSession resolveSession(String token, String deviceFingerprint, String clientIp) {
        if (token == null || token.isBlank()) {
            // 空 token 头按无效处理
            throw new BizException(ErrorCode.TOKEN_INVALID, "token 为空");
        }
        String key = props.getTokenKeyPrefix() + token.trim();
        String raw = redis.opsForValue().get(key);
        if (raw == null || raw.isBlank()) {
            // Redis key 不存在：要么 TTL 到期，要么是伪造 token —— 统一报「过期/不存在」
            throw new BizException(ErrorCode.TOKEN_EXPIRED,
                    "token=" + token.substring(0, Math.min(8, token.length())) + "…");
        }

        // 1) 反序列化结构化会话；非 JSON（旧版纯 userId 值/坏数据）一律视为不兼容 → 重新登录
        TokenSession session;
        try {
            session = objectMapper.readValue(raw, TokenSession.class);
        } catch (Exception e) {
            log.warn("[AuthService] token 值不是结构化会话（旧版 token？），视为失效 len={}", raw.length());
            throw new BizException(ErrorCode.TOKEN_EXPIRED, "token 结构不兼容，请重新登录");
        }

        // 2) 改密纪元：不一致说明该 token 签发后用户已改密 → 即刻失效
        long currentEpoch = readEpoch(session.userId());
        if (currentEpoch != session.pwdEpoch()) {
            log.info("[AuthService] token 密码纪元已失效 userId={} tokenEpoch={} dbEpoch={}",
                    session.userId(), session.pwdEpoch(), currentEpoch);
            throw new BizException(ErrorCode.TOKEN_EXPIRED, "密码已变更，请重新登录");
        }

        // 3) 设备指纹「强绑定」：签发时绑定了指纹的，请求指纹必须一致，不一致即拒绝。
        //    签发时未带指纹（stored 为空）则不做设备校验——演示/Postman 友好。
        String storedFp = session.deviceFingerprint();
        if (storedFp != null && !storedFp.isBlank()) {
            String reqFp = deviceFingerprint == null ? "" : deviceFingerprint.trim();
            if (!storedFp.equals(reqFp)) {
                log.warn("[AuthService] 设备指纹不匹配 userId={} stored={} req={}",
                        session.userId(), storedFp, reqFp);
                throw new BizException(ErrorCode.TOKEN_DEVICE_MISMATCH, "device fingerprint mismatch");
            }
        }

        // 4) IP「弱绑定」：默认仅告警放行（NAT/移动网络出口 IP 常漂移，强绑误杀率高）；
        //    rag.auth.ip-strict=true 时升级为拒绝（固定办公网/VPN 场景再开）。
        String storedIp = session.loginIp();
        if (storedIp != null && !storedIp.isBlank() && clientIp != null && !storedIp.equals(clientIp)) {
            if (props.isIpStrict()) {
                log.warn("[AuthService][ip-strict] 登录 IP 变化拒绝 userId={} stored={} req={}",
                        session.userId(), storedIp, clientIp);
                throw new BizException(ErrorCode.TOKEN_DEVICE_MISMATCH, "ip mismatch");
            }
            // 演示默认：只告警，不拦截
            log.warn("[AuthService] 登录 IP 漂移（仅告警放行，rag.auth.ip-strict=false）userId={} stored={} req={}",
                    session.userId(), storedIp, clientIp);
        }

        // 5) R2-B3 滑动续期：剩余 TTL 低于阈值则续回满额（活跃会话不过期）
        if (props.isSlidingRenewalEnabled()) {
            Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
            if (ttl != null && ttl > 0 && ttl < props.getSlidingRenewalThresholdSeconds()) {
                redis.expire(key, Duration.ofSeconds(session.ttlSeconds()));
                log.info("[AuthService] 滑动续期 userId={} oldTtl={}s → {}s",
                        session.userId(), ttl, session.ttlSeconds());
            }
        }
        return session;
    }

    /**
     * 按 token 解析用户 ID（兼容旧调用）。
     *
     * @param token             X-Auth-Token 头值
     * @param deviceFingerprint 当前请求 X-Device-Fingerprint（可空）
     * @param clientIp          当前请求 IP
     * @return userId
     */
    public String resolveUserId(String token, String deviceFingerprint, String clientIp) {
        return resolveSession(token, deviceFingerprint, clientIp).userId();
    }

    /**
     * 当前登录用户信息（/api/auth/me）。
     *
     * @param token             X-Auth-Token 头值
     * @param deviceFingerprint 当前请求设备指纹
     * @param clientIp          当前请求 IP
     * @return UserEntity（userId/displayName/role）
     */
    public UserEntity me(String token, String deviceFingerprint, String clientIp) {
        String userId = resolveUserId(token, deviceFingerprint, clientIp);
        return userRepo.findById(userId)
                .orElseThrow(() -> new BizException(ErrorCode.UNAUTHORIZED, "用户已不存在: " + userId));
    }

    /**
     * 登出：删除 Redis token 映射（服务端会话即时失效，无需黑名单）。
     *
     * @param token X-Auth-Token 头值
     * @return 被删除的 key 是否存在
     */
    public boolean logout(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String key = props.getTokenKeyPrefix() + token.trim();
        Boolean deleted = redis.delete(key);
        log.info("[AuthService] 登出 token={}…, deleted={}", token.substring(0, Math.min(8, token.length())), deleted);
        return Boolean.TRUE.equals(deleted);
    }

    /**
     * 读取某用户的「改密纪元」（缺省 0）。
     *
     * @param userId 用户 ID
     * @return 当前纪元号
     */
    private long readEpoch(String userId) {
        String v = redis.opsForValue().get(props.getTokenEpochKeyPrefix() + userId);
        if (v == null || v.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 空串转 null（指纹/IP 为空表示「未采集、不绑定」）。
     *
     * @param s 原始字符串
     * @return null 或 trim 后的值
     */
    private static String blankToNull(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        return s.trim();
    }

    /**
     * 解析客户端 IP：优先取 X-Forwarded-For 首跳（最左），否则 remoteAddr。
     * 代理部署注意：只有当请求确实来自**受信反向代理**时 XFF 才可信——
     * 直连公网时客户端可自行伪造 X-Forwarded-For；生产应由网关覆盖/校验该头，
     * 应用只认受信代理写入的值。
     *
     * @param request HTTP 请求
     * @return 客户端 IP 字符串
     */
    public static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return request.getRemoteAddr();
    }
}
