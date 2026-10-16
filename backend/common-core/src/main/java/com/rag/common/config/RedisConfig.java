package com.rag.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * ============================================================================
 * Redis 配置
 * ----------------------------------------------------------------------------
 * 职责：
 *   暴露 {@link StringRedisTemplate}（字符串序列化，会话窗口消息即 String，
 *   避免默认 JDK 序列化带来的乱码与跨语言不兼容）。
 *
 * 演示代码（Demo）：
 *   - 会话窗口直接用 StringRedisTemplate；
 * 生产推荐写法（Prod）：
 *   - 消息 JSON 序列化 + TTL + 大小上限裁剪，Redis Cluster 模式下注意 key 槽位。
 */
@Configuration
public class RedisConfig {

    /**
     * 构造 StringRedisTemplate。
     *
     * @param factory Spring Boot 自动装配的 RedisConnectionFactory（从 application.yml 读 host/port/password）
     * @return StringRedisTemplate 实例
     */
    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }
}
