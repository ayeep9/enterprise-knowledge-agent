package com.rag.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * LLM 大模型配置属性（rag.llm.*）——P5 网关通用化
 * ----------------------------------------------------------------------------
 * 默认 OpenAI 兼容协议（Ollama /v1），模型 qwen3-4b:latest（与本机 Ollama 对齐）。
 * ModelGateway 接口的多厂商扩展点：gateway-type=openai-compat 走本默认实现；
 *   未来加 DeepSeek/通义原生协议时，新增 ModelGateway 实现类 +
 *   @ConditionalOnProperty(name="rag.llm.gateway-type", havingValue="xxx") 即可切换。
 */
@Data
@ConfigurationProperties(prefix = "rag.llm")
public class LlmProperties {

    /** OpenAI 兼容 base-url（本地 Ollama http://localhost:11434/v1） */
    private String baseUrl = "http://localhost:11434/v1";

    /**
     * 网关类型（演示默认 openai-compat）。
     * 生产推荐写法（Prod）：不同厂商原生协议各自实现一个 ModelGateway +
     * @ConditionalOnProperty(name="rag.llm.gateway-type", havingValue="deepseek")，
     * 例如 DeepSeek 原生实现只需把 base-url 指向 https://api.deepseek.com/v1、带上 api-key。
     */
    private String gatewayType = "openai-compat";

    /**
     * API Key（演示本地 Ollama 不需要，空串则不发 Authorization 头）。
     * 生产推荐写法（Prod）：通过环境变量 RAG_LLM_API_KEY 注入，严禁明文写进 yml/入库。
     */
    private String apiKey = "";

    /** 聊天模型名（本机 Ollama 现存 qwen3-4b:latest） */
    private String model = "qwen3-4b:latest";

    /** 连接建立超时（秒）：TCP 建连阶段，默认 5s，快速暴露网络不通 */
    private int connectTimeoutSeconds = 5;

    /**
     * 读取超时（秒）：block() 等待响应体的总时长（qwen3 带 thinking 首包慢，留 120s）。
     * 兼容别名：历史字段 timeoutSeconds 即读取超时，保留以兼容既有配置。
     */
    private int timeoutSeconds = 120;

    /** 采样温度（演示固定 0.1，输出更稳定） */
    private double temperature = 0.1;

    /**
     * P5-C：是否启用 LLM stream=true 逐 token 真流式（默认 true）。
     * true  ：最终答案走 OpenAI 兼容 SSE（data: chunk）逐 token 产出 delta；
     * false ：回退 P5-A——同步跑完整答案后按 20 字分段回放 delta（零侵入兜底）。
     * Demo：本地 Ollama /v1 原生支持 stream；Prod：同协议厂商均兼容。
     */
    private boolean streamEnabled = true;
}
