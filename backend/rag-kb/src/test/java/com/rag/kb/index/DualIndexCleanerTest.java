package com.rag.kb.index;

import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.vector.MilvusVectorStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * P18 双索引原子清理单测（门禁②）：Milvus + BM25 都必须尝试，任一失败即不通过并带原因。
 */
class DualIndexCleanerTest {

    private MilvusVectorStore vectorStore;
    private Bm25Index bm25Index;
    private DualIndexCleaner cleaner;

    @BeforeEach
    void setUp() {
        vectorStore = mock(MilvusVectorStore.class);
        bm25Index = mock(Bm25Index.class);
        cleaner = new DualIndexCleaner(vectorStore, bm25Index);
    }

    @Test
    @DisplayName("两路都成功 → ok 且无错误信息")
    void bothSucceed() {
        DualIndexCleaner.CleanResult result = cleaner.clean(11L);

        assertTrue(result.ok());
        assertTrue(result.vectorOk());
        assertTrue(result.bm25Ok());
        assertNull(result.error());
        verify(vectorStore).deleteByDocId(11L);
        verify(bm25Index).removeByDocId(11L);
    }

    @Test
    @DisplayName("Milvus 失败 → 不等于成功，BM25 仍被尝试，错误含 Milvus")
    void milvusFailureStillTriesBm25() {
        doThrow(new IllegalStateException("milvus down")).when(vectorStore).deleteByDocId(12L);

        DualIndexCleaner.CleanResult result = cleaner.clean(12L);

        assertFalse(result.ok());
        assertFalse(result.vectorOk());
        assertTrue(result.bm25Ok());
        assertTrue(result.error().contains("Milvus 清理失败"));
        assertTrue(result.error().contains("milvus down"));
        verify(bm25Index).removeByDocId(12L);
    }

    @Test
    @DisplayName("BM25 失败 → 不等于成功，错误含 BM25")
    void bm25Failure() {
        doThrow(new RuntimeException("index locked")).when(bm25Index).removeByDocId(13L);

        DualIndexCleaner.CleanResult result = cleaner.clean(13L);

        assertFalse(result.ok());
        assertTrue(result.vectorOk());
        assertFalse(result.bm25Ok());
        assertTrue(result.error().contains("BM25 清理失败"));
        assertTrue(result.error().contains("index locked"));
    }

    @Test
    @DisplayName("两路都失败 → 错误信息用分号拼接两段原因")
    void bothFailuresAreJoined() {
        doThrow(new IllegalStateException("vector boom")).when(vectorStore).deleteByDocId(14L);
        doThrow(new IllegalStateException("bm25 boom")).when(bm25Index).removeByDocId(14L);

        DualIndexCleaner.CleanResult result = cleaner.clean(14L);

        assertFalse(result.ok());
        assertTrue(result.error().contains("Milvus 清理失败"));
        assertTrue(result.error().contains("BM25 清理失败"));
        assertTrue(result.error().contains("; "));
    }
}
