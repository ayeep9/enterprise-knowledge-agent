package com.rag.agent.toolkit.config;

import com.rag.agent.toolkit.audit.ToolAuditRepository;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.demo.ToolAgentDemo;
import com.rag.agent.toolkit.invoke.ToolArgumentValidator;
import com.rag.agent.toolkit.invoke.ToolInvocationAspect;
import com.rag.agent.toolkit.invoke.ToolPermissionEvaluator;
import com.rag.agent.toolkit.invoke.ToolRateLimiter;
import com.rag.agent.toolkit.invoke.ToolRedactor;
import com.rag.agent.toolkit.obs.ToolCallRecorder;
import com.rag.common.obs.ToolMetricsSink;
import com.rag.agent.toolkit.ratelimit.RateLimitRouter;
import com.rag.agent.toolkit.ratelimit.RedisSlidingWindowRateLimiter;
import com.rag.agent.toolkit.registry.ToolRegistry;
import com.rag.agent.toolkit.registry.ToolScanner;
import com.rag.common.obs.TokenUsageRecorder;
import com.rag.common.repository.DocPermissionRepository;
import com.rag.common.repository.DocumentRepository;
import dev.langchain4j.model.chat.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.Executor;

/**
 * ============================================================================
 * 工具中心装配 ToolkitConfiguration（P11）
 * ----------------------------------------------------------------------------
 * 通过 @EnableConfigurationProperties 注册 ToolProperties——gateway 的
 * @ConfigurationPropertiesScan 只覆盖 com.rag.{common,rag,agent,gateway}.config，
 * 不含 com.rag.agent.toolkit.config，因此必须显式注册。
 *
 * 所有 Bean 均 @ConditionalOnMissingBean，便于单测直接 new 或替换；
 * 切面 ToolInvocationAspect 带 @Component，由 gateway 的 com.rag.agent 包扫描装配。
 * ============================================================================
 */
@Configuration
@EnableConfigurationProperties(ToolProperties.class)
public class ToolkitConfiguration {

    /**
     * 注解扫描器。
     *
     * @return 扫描器
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolScanner toolScanner() {
        return new ToolScanner();
    }

    /**
     * 工具注册中心（单例）。
     *
     * @param context    Spring 容器
     * @param properties 配置
     * @param scanner    扫描器
     * @return 注册中心
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolRegistry agentToolRegistry(ApplicationContext context, ToolProperties properties,
                                          ToolScanner scanner) {
        return new ToolRegistry(context, properties, scanner);
    }

    /**
     * 入参校验器。
     *
     * @return 校验器
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolArgumentValidator toolArgumentValidator() {
        return new ToolArgumentValidator();
    }

    /**
     * 权限判定器（复用 doc_permission + documents.owner_id）。
     *
     * @param documents   文档仓库（可空）
     * @param permissions 文档权限仓库（可空）
     * @return 判定器
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolPermissionEvaluator toolPermissionEvaluator(ObjectProvider<DocumentRepository> documents,
                                                           ObjectProvider<DocPermissionRepository> permissions) {
        return new ToolPermissionEvaluator(documents.getIfAvailable(), permissions.getIfAvailable());
    }

    /**
     * 限流器。
     *
     * @return 限流器
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolRateLimiter toolRateLimiter() {
        return new ToolRateLimiter();
    }

    /**
     * Redis 分布式滑动窗口限流（P12：复用项目已有 StringRedisTemplate，不新增客户端）。
     *
     * @param redis Redis 模板
     * @return Redis 限流实现
     */
    @Bean
    @ConditionalOnMissingBean
    public RedisSlidingWindowRateLimiter redisSlidingWindowRateLimiter(StringRedisTemplate redis) {
        return new RedisSlidingWindowRateLimiter(redis);
    }

    /**
     * 限流门面（P12：按 Nacos 开关 + Redis 健康状态在分布式/单机间路由）。
     *
     * @param memory     单机限流
     * @param redis      Redis 限流（可空）
     * @param properties 配置
     * @return 门面
     */
    @Bean
    @ConditionalOnMissingBean
    public RateLimitRouter rateLimitRouter(ToolRateLimiter memory,
                                           ObjectProvider<RedisSlidingWindowRateLimiter> redis,
                                           ToolProperties properties) {
        return new RateLimitRouter(memory, redis, properties);
    }

    /**
     * 审计服务（P12：异步落 agent_tool_audit，复用审批线程池，失败不阻断）。
     *
     * @param repository 审计仓库（可空）
     * @param properties 配置
     * @param redactor   脱敏器
     * @param executor   审批线程池（可空 → 同步兜底）
     * @return 审计服务
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolAuditService toolAuditService(ObjectProvider<ToolAuditRepository> repository,
                                             ToolProperties properties, ToolRedactor redactor,
                                             @Qualifier("approvalExecutor") ObjectProvider<Executor> executor) {
        return new ToolAuditService(repository, properties, redactor, executor.getIfAvailable());
    }

    /**
     * 脱敏器。
     *
     * @param properties 配置
     * @return 脱敏器
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolRedactor toolRedactor(ToolProperties properties) {
        return new ToolRedactor(properties);
    }

    /**
     * 埋点收集器（复用 P10 TokenUsageRecorder 落 tool_records）。
     *
     * @param usageRecorder 留痕器（可空）
     * @return 收集器
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolCallRecorder toolCallRecorder(ObjectProvider<TokenUsageRecorder> usageRecorder) {
        return new ToolCallRecorder(usageRecorder);
    }

    /**
     * 示例 Agent（受 ai.agent.toolkit.demo.enabled 控制）。
     *
     * @param registry    注册中心
     * @param properties  配置
     * @param chatModel   P10 桥接模型（可空）
     * @param recorder    埋点收集器
     * @param sessionMemory P13 会话记忆提供者（可空）
     * @return Demo
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ai.agent.toolkit.demo", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    public ToolAgentDemo toolAgentDemo(ToolRegistry registry, ToolProperties properties,
                                       ObjectProvider<ChatModel> chatModel, ToolCallRecorder recorder,
                                       ObjectProvider<com.rag.agent.toolkit.session.SessionChatMemoryProvider>
                                               sessionMemory) {
        return new ToolAgentDemo(registry, properties, chatModel, recorder, sessionMemory);
    }

    /**
     * 切面（显式声明，避免依赖 @Component 扫描顺序）。
     *
     * @param registry        注册中心
     * @param properties      配置
     * @param validator       校验器
     * @param permission      权限判定
     * @param rateLimiter     限流门面（P12：分布式/单机自动路由）
     * @param redactor        脱敏器
     * @param recorder        埋点收集器
     * @param auditService    审计服务（P12）
     * @return 切面
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolInvocationAspect toolInvocationAspect(ToolRegistry registry, ToolProperties properties,
                                                     ToolArgumentValidator validator,
                                                     ToolPermissionEvaluator permission,
                                                     RateLimitRouter rateLimiter,
                                                     ToolRedactor redactor,
                                                     ToolCallRecorder recorder,
                                                     ToolAuditService auditService,
                                                     ObjectProvider<ToolMetricsSink> metricsSink) {
        return new ToolInvocationAspect(registry, properties, validator, permission, rateLimiter,
                redactor, recorder, auditService, metricsSink.getIfAvailable());
    }
}
