package com.rag.bridge.langchain4j.config;

import com.rag.bridge.langchain4j.bridge.BridgeCircuitBreaker;
import com.rag.bridge.langchain4j.demo.BridgeAgentDemo;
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
                                             ObjectProvider<BridgeAgentDemo> demoProvider) {
        return new BridgeController(properties, chatModelProvider, streamingChatModelProvider,
                breakerProvider, demoProvider);
    }
}
