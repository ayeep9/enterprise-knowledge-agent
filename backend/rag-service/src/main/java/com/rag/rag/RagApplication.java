package com.rag.rag;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * ============================================================================
 * rag-service 独立启动类（分布式 P1/P2/P4-1）
 * ----------------------------------------------------------------------------
 * P4-1：补 EntityScan + EnableJpaRepositories，独立 18082 暴露 /internal/retrieve。
 */
@SpringBootApplication(scanBasePackages = {"com.rag.common", "com.rag.rag"})
@EntityScan(basePackages = {"com.rag.common.entity"})
@EnableJpaRepositories(basePackages = {"com.rag.common.repository"})
@ConfigurationPropertiesScan({"com.rag.common.config", "com.rag.rag.config"})
public class RagApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagApplication.class, args);
    }
}
