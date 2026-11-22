package com.rag.kb.retrieval.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 缓存元数据编解码单测：只存 id/分数/排序，不存正文（硬约束 4）。
 */
class RetrievalCacheCodecTest {

    @Test
    @DisplayName("编码→解码 无损往返（含中文标题）")
    void roundTrip() {
        List<RetrievalCacheEntry> entries = List.of(
                new RetrievalCacheEntry(11L, 0, "员工手册.txt", 0.9012, 0.8123, 0.7234, "both", 0),
                new RetrievalCacheEntry(22L, 3, "合规制度（2026 版）.pdf", 0.5, 0.4, 0.3, "vector", 1));
        String encoded = RetrievalCacheCodec.encode(entries);
        List<RetrievalCacheEntry> decoded = RetrievalCacheCodec.decode(encoded);
        assertEquals(2, decoded.size());
        assertEquals(11L, decoded.get(0).docId());
        assertEquals("员工手册.txt", decoded.get(0).title());
        assertEquals("合规制度（2026 版）.pdf", decoded.get(1).title());
        assertEquals("both", decoded.get(0).source());
        assertEquals(1, decoded.get(1).rank());
        assertTrue(!encoded.contains("正文"), "编码串不应包含正文");
    }

    @Test
    @DisplayName("非法/空串解码返回空列表（容错，不抛异常）")
    void corruptDecodedAsEmpty() {
        assertTrue(RetrievalCacheCodec.decode(null).isEmpty());
        assertTrue(RetrievalCacheCodec.decode("").isEmpty());
        assertTrue(RetrievalCacheCodec.decode("v9|abc").isEmpty());
        assertTrue(RetrievalCacheCodec.decode("v1|2|11").isEmpty());
    }

    @Test
    @DisplayName("空列表编码后可解码为空列表")
    void emptyList() {
        String encoded = RetrievalCacheCodec.encode(List.of());
        assertTrue(RetrievalCacheCodec.decode(encoded).isEmpty());
    }
}
