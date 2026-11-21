package com.rag.bridge.langchain4j.config;

import com.rag.bridge.langchain4j.bridge.BridgeCircuitBreaker;
import com.rag.bridge.langchain4j.bridge.SpringAiToLangChain4jChatModel;
import com.rag.bridge.langchain4j.bridge.SpringAiToLangChain4jStreamingChatModel;
import com.rag.bridge.langchain4j.demo.BridgeAgentDemo;
import com.rag.bridge.langchain4j.web.BridgeController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P10 门禁①：桥接 Bean 可注入；ai.bridge.enabled=false 时桥接 Bean 全部不加载，
 * 但 Spring AI 原生模型与状态端点仍在（回退「只用 Spring AI」）。
 */
class BridgeToggleTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(BridgeAutoConfiguration.class));

    @Test
    void bridgeBeansLoadWhenEnabled() {
        runner.withPropertyValues("ai.bridge.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    // @RefreshScope 会生成 scopedTarget.* 代理，故按 Bean 名与可解析实例校验
                    assertThat(context).hasBean("springAiChatModel");
                    assertThat(context.getBean(org.springframework.ai.chat.model.ChatModel.class)).isNotNull();
                    assertThat(context).hasSingleBean(dev.langchain4j.model.chat.ChatModel.class);
                    assertThat(context).hasSingleBean(dev.langchain4j.model.chat.StreamingChatModel.class);
                    assertThat(context).hasSingleBean(BridgeAgentDemo.class);
                    assertThat(context).hasSingleBean(BridgeCircuitBreaker.class);
                    assertThat(context).hasSingleBean(BridgeController.class);
                    assertThat(context.getBean(dev.langchain4j.model.chat.ChatModel.class))
                            .isInstanceOf(SpringAiToLangChain4jChatModel.class);
                    assertThat(context.getBean(dev.langchain4j.model.chat.StreamingChatModel.class))
                            .isInstanceOf(SpringAiToLangChain4jStreamingChatModel.class);
                });
    }

    @Test
    void bridgeBeansAbsentWhenDisabled() {
        runner.withPropertyValues("ai.bridge.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(dev.langchain4j.model.chat.ChatModel.class);
                    assertThat(context).doesNotHaveBean(dev.langchain4j.model.chat.StreamingChatModel.class);
                    assertThat(context).doesNotHaveBean(BridgeAgentDemo.class);
                    assertThat(context).doesNotHaveBean(BridgeCircuitBreaker.class);
                    // 原生 Spring AI 模型与运维端点不受开关影响
                    assertThat(context).hasBean("springAiChatModel");
                    assertThat(context.getBean(org.springframework.ai.chat.model.ChatModel.class)).isNotNull();
                    assertThat(context).hasSingleBean(BridgeController.class);
                });
    }

    @Test
    void demoCanBeDisabledIndependently() {
        runner.withPropertyValues("ai.bridge.enabled=true", "ai.bridge.demo.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(dev.langchain4j.model.chat.ChatModel.class);
                    assertThat(context).doesNotHaveBean(BridgeAgentDemo.class);
                });
    }
}
