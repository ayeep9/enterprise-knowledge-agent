package com.rag.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * ============================================================================
 * gateway-service 聚合启动类（分布式 P1/P2/P4-1）
 * ----------------------------------------------------------------------------
 * P4-1：@EnableFeignClients 启用 OpenFeign，经 Nacos 发现 rag-rag / rag-agent。
 */
@EnableFeignClients(basePackages = {"com.rag.gateway.feign", "com.rag.agent.feign"})
@SpringBootApplication(scanBasePackages = {
        "com.rag.common", "com.rag.rag", "com.rag.agent", "com.rag.gateway", "com.rag.kb"})
// split-package 后启动类位于 com.rag.gateway，JPA 自动扫描根失效，需显式指定 entity/repository 包
// P12：审计实体/仓库在 agent-toolkit 模块（com.rag.agent.toolkit.audit），显式纳入扫描
// P13：会话实体/仓库（com.rag.agent.toolkit.session）同样显式纳入
// P17：知识库导入实体/仓库（com.rag.kb.entity / com.rag.kb.repository）显式纳入
@EntityScan(basePackages = {"com.rag.common.entity", "com.rag.agent.toolkit.audit",
        "com.rag.agent.toolkit.session", "com.rag.kb.entity"})
@EnableJpaRepositories(basePackages = {"com.rag.common.repository", "com.rag.agent.toolkit.audit",
        "com.rag.agent.toolkit.session", "com.rag.kb.repository"})
@ConfigurationPropertiesScan({
        "com.rag.common.config", "com.rag.rag.config",
        "com.rag.agent.config", "com.rag.gateway.config", "com.rag.kb.config",
        "com.rag.gateway.approval", "com.rag.gateway.nacos",
        // P28：模型池配置（rag.model.route.*，Nacos 热刷新）
        "com.rag.agent.modelpool"})
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}