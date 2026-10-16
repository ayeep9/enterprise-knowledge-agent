package com.rag.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * ============================================================================
 * 企业私有知识库 Agent —— SpringBoot 启动类（P1 MVP）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 启动内嵌 Tomcat（端口 18080），装配 Web/JPA/Redis/WebFlux 全部自动配置；
 *   2. {@link ConfigurationPropertiesScan} 扫描 config 包下 @ConfigurationProperties 属性类。
 *
 * 生产注意事项（Prod）：
 *   - 演示代码（Demo）：单实例运行，无优雅停机调优、无连接池参数外部化；
 *   - 生产推荐写法：拆分 profile、接入配置中心（Nacos/Apollo）、开启 actuator 安全端点、
 *     镜像内以非 root 用户运行、健康检查交给 k8s liveness/readiness。
 * ============================================================================
 */
@SpringBootApplication
@ConfigurationPropertiesScan("com.rag.agent.config")
public class RAGAgentApplication {

    /**
     * 应用入口。
     *
     * @param args 命令行参数（透传给 SpringApplication）
     */
    public static void main(String[] args) {
        SpringApplication.run(RAGAgentApplication.class, args);
    }
}
