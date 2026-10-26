package com.rag.rag.retrieve;

import java.util.List;

/**
 * ============================================================================
 * 旧重排器适配器 LegacyRerankerProcessor（P8 新增）
 * ----------------------------------------------------------------------------
 * 把既有 {@link Reranker} 实现（demo / llm）适配为 {@link RerankProcessor}，
 * 使 P2/P3 的历史实现与 P8 策略层统一编排，且不修改原实现与既有单测。
 * ============================================================================
 */
public class LegacyRerankerProcessor implements RerankProcessor {

    /** 被适配的旧实现 */
    private final Reranker delegate;

    /**
     * 构造。
     *
     * @param delegate 旧 Reranker 实现
     */
    public LegacyRerankerProcessor(Reranker delegate) {
        this.delegate = delegate;
    }

    /** {@inheritDoc} */
    @Override
    public String name() {
        return delegate.name();
    }

    /** {@inheritDoc} */
    @Override
    public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
        return delegate.rerank(query, candidates);
    }
}
