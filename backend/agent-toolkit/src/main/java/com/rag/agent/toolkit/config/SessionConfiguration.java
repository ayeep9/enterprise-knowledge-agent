package com.rag.agent.toolkit.config;

import com.rag.agent.toolkit.session.MemoryCompressor;
import com.rag.agent.toolkit.session.SessionChatMemoryProvider;
import com.rag.agent.toolkit.session.SessionCleanupScheduler;
import com.rag.agent.toolkit.session.SessionManager;
import com.rag.agent.toolkit.session.SessionStreamWriter;
import com.rag.agent.toolkit.session.AgentSessionMessageRepository;
import com.rag.agent.toolkit.session.AgentSessionRepository;
import dev.langchain4j.model.chat.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.Executor;

/**
 * ============================================================================
 * 会话模块装配 SessionConfiguration（P13 交付物 1/4/5/7）
 * ----------------------------------------------------------------------------
 * 所有 Bean 均 @ConditionalOnMissingBean，便于测试替换；
 * 异步线程池复用 P12 的 approvalExecutor（不新增线程池，遵守硬约束）；
 * 压缩器复用 P10 桥接 ChatModel（ObjectProvider 懒取，模型未就绪也不影响启动）。
 * ============================================================================
 */
@Configuration
@EnableConfigurationProperties(SessionProperties.class)
public class SessionConfiguration {

    /**
     * 会话管理器。
     *
     * @param sessions    会话仓库
     * @param messages    消息仓库
     * @param properties  配置
     * @param compressors 压缩器（可空）
     * @param executor    异步写线程池（可空 → 同步写）
     * @return 管理器
     */
    @Bean
    @ConditionalOnMissingBean
    public SessionManager sessionManager(AgentSessionRepository sessions, AgentSessionMessageRepository messages,
                                         SessionProperties properties,
                                         ObjectProvider<MemoryCompressor> compressors,
                                         @Qualifier("approvalExecutor") ObjectProvider<Executor> executor) {
        return new SessionManager(sessions, messages, properties, compressors, executor.getIfAvailable());
    }

    /**
     * 记忆压缩器（走桥接 ChatModel）。
     *
     * @param chatModels Spring AI ChatModel（桥接层暴露）
     * @param executor   压缩超时保护线程池（复用 approvalExecutor）
     * @return 压缩器
     */
    @Bean
    @ConditionalOnMissingBean
    public MemoryCompressor memoryCompressor(ObjectProvider<ChatModel> chatModels,
                                             @Qualifier("approvalExecutor") ObjectProvider<Executor> executor) {
        return new MemoryCompressor(chatModels, executor);
    }

    /**
     * LangChain4j 记忆提供者。
     *
     * @param manager 会话管理器
     * @return provider
     */
    @Bean
    @ConditionalOnMissingBean
    public SessionChatMemoryProvider sessionChatMemoryProvider(SessionManager manager) {
        return new SessionChatMemoryProvider(manager);
    }

    /**
     * P15 流式会话写入策略（只组合 SessionManager 公开方法，不改 P13 CRUD）。
     *
     * @param manager    会话管理器
     * @param properties 会话配置
     * @return 写入策略
     */
    @Bean
    @ConditionalOnMissingBean
    public SessionStreamWriter sessionStreamWriter(SessionManager manager, SessionProperties properties) {
        return new SessionStreamWriter(manager, properties);
    }

    /**
     * TTL 清理定时任务。
     *
     * @param manager 会话管理器
     * @return 调度器
     */
    @Bean
    @ConditionalOnMissingBean
    public SessionCleanupScheduler sessionCleanupScheduler(SessionManager manager) {
        return new SessionCleanupScheduler(manager);
    }
}