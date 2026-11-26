package com.rag.gateway.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.gateway.config.AuthProperties;
import com.rag.common.dto.response.LoginResult;
import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;
import com.rag.common.tenant.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R2 阶段B 观察#2：AuthService 单元测试。
 * 覆盖 B1（BCrypt 必填/错误码不泄露）、B2（设备指纹强绑定、IP 弱绑定）、B3（滑动续期/改密纪元）。
 * 全部依赖 mock，不触达真实 Redis/MySQL；BCrypt 用真实编码器（单次 ~50ms，用例量小可接受）。
 */
class AuthServiceTest {

    /** 用户仓库 mock */
    private UserRepository userRepo;

    /** Redis mock */
    private StringRedisTemplate redis;

    /** ValueOperations mock */
    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> ops;

    /** 真实 BCrypt 编码器（校验 matches/encode 行为） */
    private PasswordEncoder encoder;

    /** 真实 ObjectMapper（结构化 token JSON 序列化口径与生产一致） */
    private ObjectMapper objectMapper;

    /** 认证配置 */
    private AuthProperties props;

    /** 被测服务 */
    private AuthService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        userRepo = mock(UserRepository.class);
        redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        encoder = new BCryptPasswordEncoder();
        objectMapper = new ObjectMapper();
        props = new AuthProperties();
        // 默认配置：前缀 auth:token:，TTL 24h，ip-strict=false，滑动续期开（阈值 6h）
        service = new AuthService(userRepo, redis, props, encoder, objectMapper);
    }

    /** 构造一个带 BCrypt 哈希的种子用户 alice（演示密码 rag123456） */
    private UserEntity aliceWithHash() {
        UserEntity u = new UserEntity();
        u.setUserId("alice");
        u.setDisplayName("爱丽丝");
        u.setRole("ADMIN");
        u.setPasswordHash(encoder.encode("rag123456"));
        return u;
    }

    /** 把结构化会话序列化为 Redis 里的 JSON 字符串 */
    private String sessionJson(String userId, String fp, String ip, long epoch) throws Exception {
        TokenSession s = new TokenSession(userId, fp, ip, System.currentTimeMillis(), 86400L, epoch, TenantContext.DEFAULT_TENANT);
        return objectMapper.writeValueAsString(s);
    }

    // ==================== B1：BCrypt 登录 ====================

    @Test
    void login_correctPassword_issuesStructuredToken() {
        when(userRepo.findAnyTenantById("alice")).thenReturn(Optional.of(aliceWithHash()));
        // 改密纪元缺省 0
        when(ops.get(props.getTokenEpochKeyPrefix() + "alice")).thenReturn(null);

        LoginResult r = service.login("alice", "rag123456", "fp-device-A", "127.0.0.1");

        assertNotNull(r.token());
        assertEquals(64, r.token().length());
        assertEquals("alice", r.userId());
        // Redis value 是结构化 JSON（含 userId + 设备指纹），TTL 24h
        verify(ops).set(startsWith("auth:token:"),
                contains("\"userId\":\"alice\""), eq(Duration.ofHours(24)));
    }

    @Test
    void login_missingPassword_throwsBadRequest() {
        BizException e = assertThrows(BizException.class,
                () -> service.login("alice", null, null, "127.0.0.1"));
        assertEquals(ErrorCode.BAD_REQUEST.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void login_wrongPassword_throwsAuthFailed() {
        when(userRepo.findAnyTenantById("alice")).thenReturn(Optional.of(aliceWithHash()));

        BizException e = assertThrows(BizException.class,
                () -> service.login("alice", "wrong-pass", null, "127.0.0.1"));
        // 密码错误 → 统一 AUTH_FAILED（不泄露账号存在性）
        assertEquals(ErrorCode.AUTH_FAILED.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void login_unknownUser_throwsSameAuthFailedAsWrongPassword() {
        when(userRepo.findAnyTenantById("ghost")).thenReturn(Optional.empty());

        BizException e = assertThrows(BizException.class,
                () -> service.login("ghost", "whatever", null, "127.0.0.1"));
        // 用户不存在 与 密码错误同码同 message：不泄露账号是否存在
        assertEquals(ErrorCode.AUTH_FAILED.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void login_userWithoutHash_throwsPasswordNotSet() {
        UserEntity noHash = aliceWithHash();
        noHash.setPasswordHash(null);
        when(userRepo.findAnyTenantById("alice")).thenReturn(Optional.of(noHash));

        BizException e = assertThrows(BizException.class,
                () -> service.login("alice", "rag123456", null, "127.0.0.1"));
        assertEquals(ErrorCode.PASSWORD_NOT_SET.getCode(), e.getErrorCode().getCode());
    }

    // ==================== resolve：基础 ====================

    @Test
    void resolve_validToken_returnsUserId() throws Exception {
        when(ops.get("auth:token:abc123")).thenReturn(sessionJson("alice", null, "127.0.0.1", 0));
        when(redis.getExpire("auth:token:abc123", TimeUnit.SECONDS)).thenReturn(80000L);

        assertEquals("alice", service.resolveUserId("abc123", null, "127.0.0.1"));
    }

    @Test
    void resolve_missingToken_throwsTokenExpired() {
        when(ops.get(any())).thenReturn(null);

        BizException e = assertThrows(BizException.class,
                () -> service.resolveUserId("forged", null, "127.0.0.1"));
        assertEquals(ErrorCode.TOKEN_EXPIRED.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void resolve_blankToken_throwsTokenInvalid() {
        BizException e = assertThrows(BizException.class, () -> service.resolveUserId("  ", null, null));
        assertEquals(ErrorCode.TOKEN_INVALID.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void resolve_legacyPlainValue_throwsTokenExpired() {
        // 旧版「value=纯 userId」不兼容 → 视为失效（结构升级的干净断裂）
        when(ops.get("auth:token:old")).thenReturn("alice");
        BizException e = assertThrows(BizException.class,
                () -> service.resolveUserId("old", null, "127.0.0.1"));
        assertEquals(ErrorCode.TOKEN_EXPIRED.getCode(), e.getErrorCode().getCode());
    }

    // ==================== B2：设备指纹 / IP 绑定 ====================

    @Test
    void resolve_deviceFingerprintMismatch_rejected() throws Exception {
        when(ops.get("auth:token:t1")).thenReturn(sessionJson("alice", "fp-A", "127.0.0.1", 0));

        BizException e = assertThrows(BizException.class,
                () -> service.resolveUserId("t1", "fp-EVIL", "127.0.0.1"));
        assertEquals(ErrorCode.TOKEN_DEVICE_MISMATCH.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void resolve_sameDeviceFingerprint_passes() throws Exception {
        when(ops.get("auth:token:t1")).thenReturn(sessionJson("alice", "fp-A", "127.0.0.1", 0));
        when(redis.getExpire("auth:token:t1", TimeUnit.SECONDS)).thenReturn(80000L);
        assertEquals("alice", service.resolveUserId("t1", "fp-A", "127.0.0.1"));
    }

    @Test
    void resolve_ipChange_defaultWarnOnly_stillPasses() throws Exception {
        // 默认 ip-strict=false：IP 变化仅告警、仍放行
        when(ops.get("auth:token:t2")).thenReturn(sessionJson("alice", null, "1.1.1.1", 0));
        when(redis.getExpire("auth:token:t2", TimeUnit.SECONDS)).thenReturn(80000L);
        assertEquals("alice", service.resolveUserId("t2", null, "2.2.2.2"));
    }

    @Test
    void resolve_ipChange_strictMode_rejected() throws Exception {
        props.setIpStrict(true);
        when(ops.get("auth:token:t3")).thenReturn(sessionJson("alice", null, "1.1.1.1", 0));

        BizException e = assertThrows(BizException.class,
                () -> service.resolveUserId("t3", null, "2.2.2.2"));
        assertEquals(ErrorCode.TOKEN_DEVICE_MISMATCH.getCode(), e.getErrorCode().getCode());
    }

    // ==================== B3：改密纪元 / 滑动续期 ====================

    @Test
    void resolve_pwdEpochChanged_tokenInvalidated() throws Exception {
        // token 签发时 epoch=0，改密后服务端纪元变 1 → 旧 token 即刻失效（无黑名单）
        when(ops.get("auth:token:t4")).thenReturn(sessionJson("alice", null, "127.0.0.1", 0));
        when(ops.get(props.getTokenEpochKeyPrefix() + "alice")).thenReturn("1");

        BizException e = assertThrows(BizException.class,
                () -> service.resolveUserId("t4", null, "127.0.0.1"));
        assertEquals(ErrorCode.TOKEN_EXPIRED.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void resolve_ttlBelowThreshold_slidingRenewsToFull() throws Exception {
        // 剩余 TTL=100s < 阈值 21600s → 续回满额 86400s
        when(ops.get("auth:token:t5")).thenReturn(sessionJson("alice", null, "127.0.0.1", 0));
        when(redis.getExpire("auth:token:t5", TimeUnit.SECONDS)).thenReturn(100L);

        assertEquals("alice", service.resolveUserId("t5", null, "127.0.0.1"));
        verify(redis).expire(eq("auth:token:t5"), eq(Duration.ofSeconds(86400L)));
    }

    @Test
    void resolve_ttlAboveThreshold_noRenewal() throws Exception {
        // 剩余 TTL=80000s > 阈值 → 不续期
        when(ops.get("auth:token:t6")).thenReturn(sessionJson("alice", null, "127.0.0.1", 0));
        when(redis.getExpire("auth:token:t6", TimeUnit.SECONDS)).thenReturn(80000L);

        assertEquals("alice", service.resolveUserId("t6", null, "127.0.0.1"));
        verify(redis, never()).expire(any(String.class), any(Duration.class));
    }

    @Test
    void resolve_slidingDisabled_noRenewalEvenWhenLow() throws Exception {
        props.setSlidingRenewalEnabled(false);
        when(ops.get("auth:token:t7")).thenReturn(sessionJson("alice", null, "127.0.0.1", 0));
        when(redis.getExpire("auth:token:t7", TimeUnit.SECONDS)).thenReturn(100L);

        assertEquals("alice", service.resolveUserId("t7", null, "127.0.0.1"));
        verify(redis, never()).expire(any(String.class), any(Duration.class));
    }

    // ==================== logout ====================

    @Test
    void logout_deletesRedisKey() {
        when(redis.delete("auth:token:abc123")).thenReturn(true);
        assertTrue(service.logout("abc123"));
        verify(redis).delete("auth:token:abc123");
    }
}
