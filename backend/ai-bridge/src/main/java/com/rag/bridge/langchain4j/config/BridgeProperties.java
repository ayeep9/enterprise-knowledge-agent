package com.rag.bridge.langchain4j.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * P10 桥接层配置属性（ai.bridge.*）
 * ----------------------------------------------------------------------------
 * 分层约定：
 *   1. 模型参数（温度 / top_p / max_tokens / 上下文窗口）由本类托管，取值链
 *      Nacos 远端配置 &gt; application.yml &gt; BridgeEnvironmentPostProcessor 兜底默认值；
 *   2. Spring AI 侧通过 {@code @RefreshScope} 重建 ChatModel 拿到新参数（不重启进程）；
 *   3. LangChain4j 侧只读：{@code defaultRequestParameters()} 暴露本类参数，业务不自行改参。
 *
 * 开关语义（硬约束：可回退）：
 *   ai.bridge.enabled=false          → 桥接 Bean 全部不加载，回退「只用 Spring AI」；
 *   ai.bridge.fallback.enabled=false → 桥接异常不再降级，按 {@link #exception} 原样包装抛出；
 *   ai.bridge.demo.enabled=false     → 示例 Agent 链 Bean 不加载。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "ai.bridge")
public class BridgeProperties {

    /** 桥接总开关：true=挂载 LangChain4j 适配器；false=只用 Spring AI（回退路径，免重启）。 */
    private boolean enabled = true;

    /** 底层 Spring AI 模型参数（Nacos 可热刷新）。 */
    private Model model = new Model();

    /** 桥接熔断/降级策略。 */
    private Fallback fallback = new Fallback();

    /** 异常透传策略。 */
    private ExceptionOptions exception = new ExceptionOptions();

    /** Agent 示例链配置。 */
    private Demo demo = new Demo();

    /** 底层模型参数：全部来自 Nacos/yml，LangChain4j 侧只读。 */
    @Data
    public static class Model {

        /** 模型名（与 rag.llm.model 对齐，默认本机 Ollama qwen3-4b:latest）。 */
        private String name = "qwen3-4b:latest";

        /** OpenAI 兼容端点（本机 Ollama /v1，或任意云端 OpenAI 兼容 base-url）。 */
        private String baseUrl = "http://127.0.0.1:11434/v1";

        /** API Key（本地 Ollama 任意非空占位；云端走环境变量注入，严禁明文入库）。 */
        private String apiKey = "ollama";

        /** 采样温度。 */
        private Double temperature = 0.2d;

        /** 核采样 top_p。 */
        private Double topP = 0.9d;

        /** 单次生成最大 token。 */
        private Integer maxTokens = 512;

        /** 上下文窗口（token 估算上限，超出由桥接层裁剪最旧消息）。 */
        private Integer contextWindow = 4096;
    }

    /** 熔断与降级：连续失败达阈值 → 打开熔断，冷却期内直接走原生 Spring AI 生成。 */
    @Data
    public static class Fallback {

        /** 熔断开启时是否自动降级回原生 Spring AI 生成（false 则异常透传）。 */
        private boolean enabled = true;

        /** 连续失败次数阈值。 */
        private int failureThreshold = 3;

        /** 熔断冷却秒数（冷却后进入半开试探）。 */
        private int cooldownSeconds = 30;
    }

    /** 异常透传：true 保留原始异常与堆栈上下文；false 屏蔽细节（仅日志留痕）。 */
    @Data
    public static class ExceptionOptions {

        /** 是否透传原始异常消息/原因（默认 true，不吞错）。 */
        private boolean passthrough = true;
    }

    /** Agent 示例链：用桥接模型 + 现有检索结果拼上下文，演示 LangChain4j 上层编排。 */
    @Data
    public static class Demo {

        /** 是否注册示例链 Bean。 */
        private boolean enabled = true;

        /** 注入 Prompt 的检索片段最大字符数（超出截断，防止撑爆上下文窗口）。 */
        private int maxContextChars = 2000;

        /** ChatMemory 保留的最大消息条数。 */
        private int maxMemoryMessages = 10;
    }

    /** 单行摘要（启动日志 / 运维状态用）。 */
    public String describe() {
        return "enabled=" + enabled
                + " model=" + model.getName()
                + " baseUrl=" + model.getBaseUrl()
                + " temperature=" + model.getTemperature()
                + " topP=" + model.getTopP()
                + " maxTokens=" + model.getMaxTokens()
                + " contextWindow=" + model.getContextWindow()
                + " fallback=" + fallback.isEnabled()
                + "(threshold=" + fallback.getFailureThreshold() + ",cooldown=" + fallback.getCooldownSeconds() + "s)"
                + " passthrough=" + exception.isPassthrough();
    }
}
