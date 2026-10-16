package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * Embedding 模型配置属性（rag.embedding.*）——P5 网关通用化
 * ----------------------------------------------------------------------------
 * OpenAI 兼容 POST {base-url}/embeddings，模型 bge-m3，维度 1024。
 * ⚠️ dimension 与 Milvus collection rag_chunks 的向量列维度**强绑定**——
 *   修改维度必须先重建 Milvus collection 并重灌全部向量，否则检索报错。
 */
@Data
@ConfigurationProperties(prefix = "rag.embedding")
public class EmbeddingProperties {

    /** OpenAI 兼容 base-url */
    private String baseUrl = "http://localhost:11434/v1";

    /**
     * 网关类型（演示默认 openai-compat，与 LLM 同构）。
     * 未来接入第三方 Embedding API（如 OpenAI text-embedding-3）时，改 base-url+api-key 即可，
     * 协议同为 OpenAI 兼容；非兼容协议则另写 EmbeddingClient 实现 + 条件装配。
     */
    private String gatewayType = "openai-compat";

    /** API Key（本地 Ollama 不需要；空串不发鉴权头；生产走 RAG_EMBEDDING_API_KEY 环境变量） */
    private String apiKey = "";

    /** Embedding 模型名（bge-m3） */
    private String model = "bge-m3";

    /** 向量维度（bge-m3 = 1024；与 Milvus collection 强绑定，改动须重建 collection） */
    private int dimension = 1024;

    /** 连接建立超时（秒） */
    private int connectTimeoutSeconds = 5;

    /** 读取超时（秒）：block() 等待响应体；历史字段 timeoutSeconds 即读取超时，保留兼容 */
    private int timeoutSeconds = 60;
}
