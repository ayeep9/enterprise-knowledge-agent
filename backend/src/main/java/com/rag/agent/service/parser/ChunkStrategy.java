package com.rag.agent.service.parser;

import java.util.List;

/**
 * ============================================================================
 * 分片策略接口 ChunkStrategy（契约 §4 service/parser 扩展点）
 * ----------------------------------------------------------------------------
 * P1 提供按字符切片的固定实现 {@link TextChunker}；
 * P2 可在此接口下新增按语义/按句子的策略，不影响上层 DocService。
 */
@FunctionalInterface
public interface ChunkStrategy {

    /**
     * 把整篇纯文本切分为若干片段。
     *
     * @param text 已提取的纯文本（可空）
     * @return 片段列表（输入为空时返回空列表，不返回 null）
     */
    List<String> chunk(String text);
}
