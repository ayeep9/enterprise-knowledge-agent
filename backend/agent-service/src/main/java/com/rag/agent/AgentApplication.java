package com.rag.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * ============================================================================
 * agent-service 独立启动类（分布式 P1）
 * ----------------------------------------------------------------------------
 * 职责：在只携带 agent + rag + common-core 依赖的 classpath 上装配 Agent 域 Bean，
 *       监听 18081，仅用于模块级健康自检（health）。
 * 说明（Demo）：P1 阶段服务间本地调用，无 RPC/Nacos；本类不依赖 gateway JAR，故控制器不会被加载。
 * 生产推荐（Prod）：P2 接入 Nacos 后改为独立进程 + 注册中心发现，与 gateway 通过 RPC 通信。
 * ============================================================================
 */
@SpringBootApplication(scanBasePackages = {
        "com.rag.common", "com.rag.rag", "com.rag.agent"})
@ConfigurationPropertiesScan({
        "com.rag.common.config", "com.rag.rag.config", "com.rag.agent.config"})
public class AgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentApplication.class, args);
    }
}
