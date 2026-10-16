package com.rag.gateway;

import com.rag.common.config.LlmProperties;
import com.rag.rag.config.EmbeddingProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * P5：LlmProperties / EmbeddingProperties 默认值绑定单测（POJO 默认值，yml 覆盖由运行时冒烟验证）。
 */
class GatewayPropertiesTest {

    /** LLM 属性默认值：openai-compat 网关、空 apiKey、connect=5s、read=120s、model=qwen3-4b:latest。 */
    @Test
    void llm_defaults() {
        LlmProperties p = new LlmProperties();
        assertEquals("openai-compat", p.getGatewayType());
        assertEquals("", p.getApiKey());
        assertEquals(5, p.getConnectTimeoutSeconds());
        assertEquals(120, p.getTimeoutSeconds());
        assertEquals("qwen3-4b:latest", p.getModel());
    }

    /** Embedding 属性默认值：openai-compat、dim=1024 与 Milvus 强绑定、connect=5/read=60。 */
    @Test
    void embedding_defaults() {
        EmbeddingProperties p = new EmbeddingProperties();
        assertEquals("openai-compat", p.getGatewayType());
        assertEquals("", p.getApiKey());
        assertEquals(1024, p.getDimension());
        assertEquals(5, p.getConnectTimeoutSeconds());
        assertEquals(60, p.getTimeoutSeconds());
    }
}
