package com.rag.bridge.langchain4j.config;

import com.rag.bridge.langchain4j.bridge.BridgeCircuitBreaker;
import com.rag.bridge.langchain4j.bridge.BridgeExceptionTranslator;
import com.rag.bridge.langchain4j.bridge.BridgeMessageMapper;
import com.rag.bridge.langchain4j.bridge.BridgeRefreshListener;
import com.rag.bridge.langchain4j.bridge.SpringAiToLangChain4jChatModel;
import com.rag.bridge.langchain4j.bridge.SpringAiToLangChain4jStreamingChatModel;
import com.rag.bridge.langchain4j.demo.BridgeAgentDemo;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * P10 桥接层装配（仅当 ai.bridge.enabled=true 时加载）
 * ----------------------------------------------------------------------------
 * 设计要点：
 *   1. 本配置内的 Bean 全部是“新增能力”，关开关即整体不加载 → 回退「只用 Spring AI」，
 *      业务侧注入点（按类型注入 LangChain4j ChatModel）随之消失，不会残留半启用状态；
 *   2. 适配器只消费 Spring AI 的 ChatModel（底层接入/参数/超时/重试全在 Spring AI 侧），
 *      LangChain4j 侧不重复实现模型访问；
 *   3. 熔断器/异常翻译器/映射器均无状态或仅内部计数，可安全被多个链共享。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "ai.bridge", name = "enabled", havingValue = "true", matchIfMissing = true)
public class BridgeConfiguration {

    @Bean
    public BridgeMessageMapper bridgeMessageMapper() {
        return new BridgeMessageMapper();
    }

    @Bean
    public BridgeExceptionTranslator bridgeExceptionTranslator(BridgeProperties properties) {
        return new BridgeExceptionTranslator(properties);
    }

    @Bean
    public BridgeCircuitBreaker bridgeCircuitBreaker(BridgeProperties properties) {
        return new BridgeCircuitBreaker(properties);
    }

    /** 非流式适配器（门禁③：输入 prompt 返回文本与原生一致）。 */
    @Bean
    public dev.langchain4j.model.chat.ChatModel springAiToLangChain4jChatModel(
            org.springframework.ai.chat.model.ChatModel springAiChatModel,
            BridgeMessageMapper mapper,
            BridgeCircuitBreaker breaker,
            BridgeExceptionTranslator translator,
            BridgeProperties properties) {
        return new SpringAiToLangChain4jChatModel(springAiChatModel, mapper, breaker, translator, properties);
    }

    /** 流式适配器（门禁④：分片顺序与内容对齐、无丢片无乱序）。 */
    @Bean
    public dev.langchain4j.model.chat.StreamingChatModel springAiToLangChain4jStreamingChatModel(
            org.springframework.ai.chat.model.ChatModel springAiChatModel,
            BridgeMessageMapper mapper,
            BridgeCircuitBreaker breaker,
            BridgeExceptionTranslator translator,
            BridgeProperties properties) {
        return new SpringAiToLangChain4jStreamingChatModel(springAiChatModel, mapper, breaker, translator, properties);
    }

    /** LangChain4j 上层编排示例（ChatMemory + 检索片段），可用 ai.bridge.demo.enabled=false 单独关闭。 */
    @Bean
    @ConditionalOnProperty(prefix = "ai.bridge.demo", name = "enabled", havingValue = "true", matchIfMissing = true)
    public BridgeAgentDemo bridgeAgentDemo(dev.langchain4j.model.chat.ChatModel chatModel,
                                           BridgeProperties properties) {
        return new BridgeAgentDemo(chatModel, properties);
    }

    /** 热刷新观测：Nacos 改参后打印桥接层当前生效参数。 */
    @Bean
    public BridgeRefreshListener bridgeRefreshListener(BridgeProperties properties) {
        return new BridgeRefreshListener(properties);
    }
}
