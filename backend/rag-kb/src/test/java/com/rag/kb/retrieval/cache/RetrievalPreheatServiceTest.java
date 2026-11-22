package com.rag.kb.retrieval.cache;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.preheat.RetrievalPreheatService;
import com.rag.kb.retrieval.cache.store.InMemoryCacheStringStore;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.HybridRetriever;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.AsyncTaskExecutor;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 缓存预热服务单测（门禁④的单测面）：任务提交、异步执行、状态查询、边界拒绝。
 */
class RetrievalPreheatServiceTest {

    private RetrievalCacheProperties properties;

    private HybridRetriever retriever;

    private DocumentRepository documentRepository;

    private InMemoryCacheStringStore store;

    private RetrievalPreheatService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new RetrievalCacheProperties();
        retriever = mock(HybridRetriever.class);
        when(retriever.retrieve(anyString(), any())).thenReturn(
                List.of(new HybridChunk(11L, 0, "员工手册.txt", "正文", 0.9, 0.8, 0.7, "both")));
        documentRepository = mock(DocumentRepository.class);
        when(documentRepository.findDocIdsByKbIdAndDeletedAtIsNull(anyString()))
                .thenReturn(List.of(11L, 22L, 33L));
        store = new InMemoryCacheStringStore();
        org.springframework.beans.factory.ObjectProvider<AsyncTaskExecutor> noExecutor =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(noExecutor.getIfAvailable()).thenReturn(null);
        service = new RetrievalPreheatService(properties, retriever, documentRepository, store, noExecutor);
    }

    @Test
    @DisplayName("提交预热任务：异步执行、状态可查、成功计数正确")
    void submitRunsAsync() throws Exception {
        RetrievalPreheatService.PreheatTask task = service.submit("kb-a", List.of("请假流程", "报销流程"));
        assertNotNull(task.taskId());
        assertEquals("kb-a", task.kbId());
        assertEquals(2, task.total());

        RetrievalPreheatService.PreheatTask last = await(task.taskId());
        assertEquals("DONE", last.state());
        assertEquals(2, last.done());
        assertEquals(2, last.ok());
        assertEquals(0, last.fail());
        assertEquals(3, last.visibleDocs(), "可见集应为该空间全部未删文档");
        verify(retriever, times(2)).retrieve(anyString(), any());
    }

    @Test
    @DisplayName("空空间（无未删文档）拒绝预热")
    void emptySpaceRejected() {
        when(documentRepository.findDocIdsByKbIdAndDeletedAtIsNull(anyString())).thenReturn(List.of());
        assertThrows(IllegalStateException.class, () -> service.submit("kb-empty", List.of("q")));
    }

    @Test
    @DisplayName("query 为空 / 超上限拒绝")
    void invalidQueriesRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.submit("kb-a", List.of("  ")));
        properties.setPreheatMaxQueries(2);
        assertThrows(IllegalArgumentException.class,
                () -> service.submit("kb-a", List.of("q1", "q2", "q3")));
    }

    @Test
    @DisplayName("开关关闭时禁止预热（门禁⑥灰度）")
    void disabledRejected() {
        properties.setEnabled(false);
        assertThrows(IllegalStateException.class, () -> service.submit("kb-a", List.of("q")));
        properties.setEnabled(true);
        properties.setPreheatEnabled(false);
        assertThrows(IllegalStateException.class, () -> service.submit("kb-a", List.of("q")));
    }

    @Test
    @DisplayName("检索异常计入失败但不中断整批")
    void failureCountedButBatchContinues() throws Exception {
        when(retriever.retrieve(anyString(), any()))
                .thenThrow(new IllegalStateException("boom"))
                .thenReturn(List.of(new HybridChunk(11L, 0, "t", "c", 0.9, 0.8, 0.7, "both")));
        RetrievalPreheatService.PreheatTask task = service.submit("kb-a", List.of("q1", "q2"));
        RetrievalPreheatService.PreheatTask last = await(task.taskId());
        assertEquals("DONE", last.state());
        assertEquals(1, last.fail());
        assertEquals(1, last.ok());
        assertEquals(2, last.done());
    }

    @Test
    @DisplayName("未知 taskId 返回空")
    void unknownTaskEmpty() {
        assertTrue(service.status("ph-not-exist").isEmpty());
    }

    private RetrievalPreheatService.PreheatTask await(String taskId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Optional<RetrievalPreheatService.PreheatTask> s = service.status(taskId);
            if (s.isPresent() && !"RUNNING".equals(s.get().state())) {
                return s.get();
            }
            Thread.sleep(50);
        }
        return service.status(taskId).orElseThrow();
    }
}
