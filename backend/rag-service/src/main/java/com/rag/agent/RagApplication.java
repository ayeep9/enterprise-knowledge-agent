package com.rag.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * ============================================================================
 * rag-service 独立启动类（分布式 P1）
 * ----------------------------------------------------------------------------
 * 职责：在只携带 rag + common-core 依赖的 classpath 上装配检索/文档域 Bean，
 *       监听 18082，仅用于模块级健康自检（health）。
 * 说明（Demo）：不执行 Flyway（spring.flyway.enabled=false），迁移统一由 gateway-service 承担，
 *       防止多服务重复迁移同一 schema（生产防重纪律）。
 * ============================================================================
 */
@SpringBootApplication
@ConfigurationPropertiesScan("com.rag.agent.config")
public class RagApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagApplication.class, args);
    }
}
