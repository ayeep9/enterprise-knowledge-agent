package com.rag.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * ============================================================================
 * gateway-service 聚合启动类（分布式 P1/P2）
 * ----------------------------------------------------------------------------
 * 职责：接入层（18080），扫描 common/rag/agent/gateway 四个根包，本地注入全部 Bean，
 *       跑完整业务链路（P2 阶段服务间仍本地调用，无 RPC）。
 * 说明（Demo）：P2 起服务注册 Nacos；注册失败不阻止启动（fail-fast 关闭，见 application.yml）。
 * 生产推荐（Prod）：P3 起经 Nacos 做服务发现后，gateway 经 RPC 调用独立部署的 agent/rag 进程。
 * ============================================================================
 */
@SpringBootApplication(scanBasePackages = {
        "com.rag.common", "com.rag.rag", "com.rag.agent", "com.rag.gateway"})
// split-package 后启动类位于 com.rag.gateway，JPA 自动扫描根失效，需显式指定 entity/repository 包
@EntityScan(basePackages = {"com.rag.common.entity"})
@EnableJpaRepositories(basePackages = {"com.rag.common.repository"})
@ConfigurationPropertiesScan({
        "com.rag.common.config", "com.rag.rag.config",
        "com.rag.agent.config", "com.rag.gateway.config"})
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
