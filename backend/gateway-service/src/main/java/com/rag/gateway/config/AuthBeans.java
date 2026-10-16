package com.rag.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * ============================================================================
 * 认证相关 Bean（R2 阶段B-B1：BCrypt 密码哈希）
 * ----------------------------------------------------------------------------
 * 只暴露 {@link PasswordEncoder}（spring-security-crypto 6.5.1 提供的 BCrypt 实现），
 * **不**引入 Spring Security 过滤链：本项目认证仍由 UserContextFilter 自研处理，
 * 避免 starter-security 自动装配把所有端点锁死。
 *
 * 演示代码（Demo）：BCrypt strength=默认 10（2^10=1024 次哈希，单次 ~50-100ms）。
 * 生产推荐写法（Prod）：按机器 CPU 上调到 12，配合登录限流防离线爆破。
 */
@Configuration
public class AuthBeans {

    /**
     * BCrypt 密码编码器（全局单例，线程安全）。
     *
     * @return BCryptPasswordEncoder
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
