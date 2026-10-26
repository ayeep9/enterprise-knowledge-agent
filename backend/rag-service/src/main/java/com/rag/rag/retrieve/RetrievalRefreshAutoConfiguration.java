package com.rag.rag.retrieve;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * 检索热刷新自动装配 RetrievalRefreshAutoConfiguration（P8 新增）
 * ----------------------------------------------------------------------------
 * 为什么需要这个类：
 *   RetrievalConfigRefreshListener 依赖 ApplicationContextAware 拿到容器再延迟取
 *   RetrievalSettings Bean。若把监听器直接写进 spring.factories 的
 *   org.springframework.context.ApplicationListener 键，Spring 只会 addApplicationListener，
 *   不会执行 Aware 回调与 Bean 生命周期 → setApplicationContext 永不被调用，刷新失效。
 *   因此改为「spring.factories 注册自动装配 + @Bean 暴露监听器」，
 *   既满足“注册至 spring.factories”的交付要求，又保证监听器是真正的 Bean。
 *
 * 生效范围：
 *   - rag-service 独立进程：加载本模块 spring.factories；
 *   - gateway 单进程：classpath 含 rag-service jar，同样自动装配（扫到同一份 spring.factories）；
 *   - agent-service：classpath 不含 rag-service 时不装配（无检索链路，无需监听）。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
public class RetrievalRefreshAutoConfiguration {

    /**
     * 注册检索配置热刷新监听器（单例，随容器启动即生效）。
     *
     * @return 监听器 Bean
     */
    @Bean
    @ConditionalOnMissingBean
    public RetrievalConfigRefreshListener retrievalConfigRefreshListener() {
        return new RetrievalConfigRefreshListener();
    }
}
