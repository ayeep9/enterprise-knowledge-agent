package com.rag.bridge.langchain4j.config;

import com.rag.bridge.langchain4j.bridge.BridgeCircuitBreaker;
import com.rag.bridge.langchain4j.demo.BridgeAgentDemo;
import com.rag.bridge.langchain4j.health.BridgeModelHealthProbe;
import com.rag.bridge.langchain4j.web.BridgeController;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * P10 桥接层 Web 入口装配（无条件加载：开关关闭时 status 仍可查，确认 Bean 未装配）
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
public class BridgeWebConfiguration {

    @Bean
    public BridgeController bridgeController(BridgeProperties properties,
                                             ObjectProvider<ChatModel> chatModelProvider,
                                             ObjectProvider<StreamingChatModel> streamingChatModelProvider,
                                             ObjectProvider<BridgeCircuitBreaker> breakerProvider,
                                             ObjectProvider<BridgeAgentDemo> demoProvider,
                                             ObjectProvider<BridgeModelHealthProbe> probeProvider) {
        return new BridgeController(properties, chatModelProvider, streamingChatModelProvider,
                breakerProvider, demoProvider, probeProvider);
    }

    /**
     * P14 模型健康探针（无条件装配：即使 ai.bridge.enabled=false 也可探测底层 Spring AI 连通性）。
     * 通过 ObjectProvider 懒解析 ChatModel，兼容 @RefreshScope 重建后的新端点。
     */
    @Bean
    public BridgeModelHealthProbe bridgeModelHealthProbe(
            ObjectProvider<org.springframework.ai.chat.model.ChatModel> springAiChatModelProvider,
            BridgeProperties properties) {
        return new BridgeModelHealthProbe(springAiChatModelProvider, properties);
    }
}
