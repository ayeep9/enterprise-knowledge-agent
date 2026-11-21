package com.rag.bridge.langchain4j.config;

import com.rag.bridge.langchain4j.springai.SpringAiModelConfiguration;
import com.rag.bridge.langchain4j.stream.StreamConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;

/**
 * ============================================================================
 * P10/P15 桥接层自动装配入口（ai-bridge 模块被依赖即生效，无需改宿主启动类扫描包）
 * ----------------------------------------------------------------------------
 * - SpringAiModelConfiguration：底层 Spring AI 模型 Bean（始终装配，作为“只用 Spring AI”回退态）；
 * - BridgeConfiguration：桥接适配器/熔断/异常翻译（仅 ai.bridge.enabled=true 装配）；
 * - BridgeWebConfiguration：运维自检入口（始终装配）；
 * - StreamConfiguration：P15 标准 SSE 流式适配器（仅 ai.agent.stream.enabled=true 装配）。
 *
 * 通过 META-INF/spring/...AutoConfiguration.imports 注册，避免宿主修改 scanBasePackages。
 * ============================================================================
 */
@AutoConfiguration
@EnableConfigurationProperties(BridgeProperties.class)
@Import({SpringAiModelConfiguration.class, BridgeConfiguration.class, BridgeWebConfiguration.class,
        StreamConfiguration.class})
public class BridgeAutoConfiguration {
}
