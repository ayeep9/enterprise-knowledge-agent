package com.rag.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * ============================================================================
 * agent-service 独立启动类（分布式 P1/P2/P4-1）
 * ----------------------------------------------------------------------------
 * P4-1：补 EntityScan + EnableJpaRepositories，独立 18081 对外；
 *       @EnableFeignClients 启用 agent→rag 远程检索（rag.call-mode=openfeign 时生效）。
 */
@EnableFeignClients(basePackages = "com.rag.agent.feign")
@SpringBootApplication(scanBasePackages = {
        "com.rag.common", "com.rag.rag", "com.rag.agent"})
@EntityScan(basePackages = {"com.rag.common.entity"})
@EnableJpaRepositories(basePackages = {"com.rag.common.repository"})
@ConfigurationPropertiesScan({
        "com.rag.common.config", "com.rag.rag.config", "com.rag.agent.config",
        // P28：模型池配置（rag.model.route.*，Nacos 热刷新）
        "com.rag.agent.modelpool"})
public class AgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentApplication.class, args);
    }
}