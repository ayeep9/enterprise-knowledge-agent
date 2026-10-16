package com.rag.agent.service.embedding;

import java.util.List;

/**
 * ============================================================================
 * Embedding 客户端接口（契约 §4：多实现扩展点）
 * ----------------------------------------------------------------------------
 * P5 提供 OpenAiCompatEmbeddingClient（OpenAI 兼容 /v1/embeddings，原 OllamaEmbeddingClient 通用化重命名）；
 * 后续可接第三方 Embedding API（改 base-url+api-key）、Cohere、本地 ONNX 等实现，配置切换即可。
 */
public interface EmbeddingClient {

    /**
     * 批量文本向量化。
     *
     * @param texts 待嵌入文本列表（非空）
     * @return 与入参等长、同序的向量列表（每个向量 dimension() 维）
     */
    List<List<Float>> embed(List<String> texts);

    /**
     * 单条文本向量化（默认方法，批量接口的便捷封装）。
     *
     * @param text 文本
     * @return 向量
     */
    default List<Float> embedOne(String text) {
        return embed(List.of(text)).get(0);
    }

    /**
     * 返回向量维度（必须与 Milvus collection vector dim 一致）。
     *
     * @return 维度（bge-m3 = 1024）
     */
    int dimension();
}
