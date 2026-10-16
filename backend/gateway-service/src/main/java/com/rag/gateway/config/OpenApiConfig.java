package com.rag.gateway.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * OpenAPI / Swagger 文档配置（springdoc 2.9.1）
 * ----------------------------------------------------------------------------
 * 访问入口：/swagger-ui.html（演示便捷调试）。
 */
@Configuration
public class OpenApiConfig {

    /**
     * 定制 OpenAPI 元信息。
     *
     * @return OpenAPI Bean
     */
    @Bean
    public OpenAPI ragOpenAPI() {
        return new OpenAPI().info(new Info()
                .title("企业私有知识库 Agent API")
                .version("P1-MVP")
                .description("文档上传→向量入库；提问→权限过滤召回→LLM 回答"));
    }
}
