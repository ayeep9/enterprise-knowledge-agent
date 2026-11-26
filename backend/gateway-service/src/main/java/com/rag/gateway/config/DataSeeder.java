package com.rag.gateway.config;

import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 种子数据初始化器 DataSeeder（契约 §6：alice 管理员 / bob 普通成员）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：
 *   - 启动时幂等确保两个种子用户存在；
 *   - R2 阶段B-B1 起：若种子用户 password_hash 为空（V4 新列 / 存量库），
 *     用演示默认密码 rag.auth.seed-demo-password（默认 rag123456）补齐 BCrypt 哈希。
 * 生产推荐写法（Prod）：
 *   - 用户体系走正式鉴权（RBAC），初始用户与首登改密流程交运维/IdP，
 *     不在应用里写死默认密码。
 */
@Slf4j
@Component
public class DataSeeder implements CommandLineRunner {

    /** 用户表 */
    private final UserRepository userRepo;

    /** BCrypt 编码器（R2-B1：给种子用户 backfill 密码哈希） */
    private final PasswordEncoder passwordEncoder;

    /** 认证配置（读取演示默认密码） */
    private final AuthProperties authProps;

    /** 原生 SQL（P30：跨租户种子用户/平台角色） */
    private final JdbcTemplate jdbcTemplate;

    /**
     * Spring 构造注入。
     *
     * @param userRepository 用户仓库
     * @param passwordEncoder BCrypt 编码器
     * @param authProps      认证配置
     */
    public DataSeeder(UserRepository userRepository, PasswordEncoder passwordEncoder, AuthProperties authProps,
                      JdbcTemplate jdbcTemplate) {
        this.userRepo = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.authProps = authProps;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 启动钩子：幂等插入 alice/bob，并为缺哈希的种子用户补齐 BCrypt 哈希。
     *
     * @param args 命令行参数（未使用）
     */
    @Override
    public void run(String... args) {
        ensureUser("alice", "爱丽丝", "ADMIN");
        ensureUser("bob", "鲍勃", "MEMBER");
        // P30：固定平台角色（V17 对新库已写，这里兼容老库）
        jdbcTemplate.update("UPDATE users SET tenant_role = 'PLATFORM_ADMIN', tenant_id = 'tenant-default' "
                + "WHERE user_id = 'alice'");
        jdbcTemplate.update("UPDATE users SET tenant_role = 'MEMBER', tenant_id = 'tenant-default' "
                + "WHERE user_id = 'bob'");
        ensureTenantUser("carol", "卡罗尔", "tenant-b", "TENANT_ADMIN");
    }

    /**
     * 幂等写入跨租户种子用户（P30 演示：carol 属于 tenant-b 的租户管理员）。
     *
     * @param userId      用户 ID
     * @param displayName 展示名
     * @param tenantId    租户
     * @param tenantRole  平台角色
     */
    private void ensureTenantUser(String userId, String displayName, String tenantId, String tenantRole) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM users WHERE user_id = ?", Integer.class, userId);
        if (count != null && count > 0) {
            return;
        }
        jdbcTemplate.update("INSERT INTO users (user_id, display_name, role, password_hash, tenant_id, tenant_role) "
                        + "VALUES (?,?,?,?,?,?)",
                userId, displayName, "MEMBER", passwordEncoder.encode(authProps.getSeedDemoPassword()),
                tenantId, tenantRole);
        log.info("[DataSeeder] 跨租户种子用户已写入: {}({}/{})", userId, tenantId, tenantRole);
    }

    /**
     * 存在则跳过插入；R2-B1：存在但 password_hash 为空则 backfill 演示密码哈希。
     * 注意：已有哈希的用户**不覆盖**——避免每次启动把用户改过的密码重置掉。
     *
     * @param userId      用户 ID
     * @param displayName 展示名
     * @param role        角色
     */
    private void ensureUser(String userId, String displayName, String role) {
        UserEntity u = userRepo.findById(userId).orElse(null);
        if (u == null) {
            u = new UserEntity();
            u.setUserId(userId);
            u.setDisplayName(displayName);
            u.setRole(role);
            log.info("[DataSeeder] 种子用户已写入: {}({})", userId, role);
        }
        // R2-B1：仅当未设置密码时 backfill；已有哈希（含用户自行改密）一律不动
        if (u.getPasswordHash() == null || u.getPasswordHash().isBlank()) {
            u.setPasswordHash(passwordEncoder.encode(authProps.getSeedDemoPassword()));
            log.info("[DataSeeder] 种子用户 {} 已 backfill 演示密码 BCrypt 哈希（明文演示密码见 README：{}）",
                    userId, authProps.getSeedDemoPassword());
        }
        userRepo.save(u);
    }
}
