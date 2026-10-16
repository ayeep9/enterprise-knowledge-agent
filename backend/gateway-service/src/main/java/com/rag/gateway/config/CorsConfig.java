package com.rag.gateway.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * ============================================================================
 * CORS 跨域配置
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：放开全部来源/方法/头，便于前端静态页直连调试；
 * 生产推荐写法（Prod）：白名单限定前端域名，携带凭证时禁止 *。
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    /**
     * 注册全局 CORS 映射。
     *
     * @param registry Spring 提供的 CORS 注册器
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .maxAge(3600);
    }
}
