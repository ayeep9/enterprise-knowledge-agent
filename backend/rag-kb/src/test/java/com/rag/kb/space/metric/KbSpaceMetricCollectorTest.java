package com.rag.kb.space.metric;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.space.metric.KbSpaceMetricCollector;
import com.rag.kb.space.metric.KbSpaceUsage;
import com.rag.rag.config.MinioProperties;
import io.minio.MinioClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 空间指标采集单测：MySQL 计数 + MinIO 前缀统计 + 失败回退任务表（P19 门禁③）。
 */
class KbSpaceMetricCollectorTest {

    private DocumentRepository documentRepository;
    private ObjectProvider<MinioClient> minioProvider;
    private ObjectProvider<KbImportTaskRepository> taskProvider;
    private MinioProperties minioProperties;
    private KbSpaceMetricCollector collector;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        documentRepository = Mockito.mock(DocumentRepository.class);
        minioProvider = Mockito.mock(ObjectProvider.class);
        taskProvider = Mockito.mock(ObjectProvider.class);
        minioProperties = new MinioProperties();
        minioProperties.setBucket("rag-docs");
        collector = new KbSpaceMetricCollector(documentRepository, minioProvider, minioProperties, taskProvider);
        when(documentRepository.countByKbIdAndDeletedAtIsNull("kb-a")).thenReturn(3L);
        when(documentRepository.sumChunkCountByKbId("kb-a")).thenReturn(42L);
    }

    @Test
    void collectFallsBackToTaskTableWhenMinioMissing() {
        when(minioProvider.getIfAvailable()).thenReturn(null);
        KbImportTaskRepository tasks = Mockito.mock(KbImportTaskRepository.class);
        when(taskProvider.getIfAvailable()).thenReturn(tasks);
        when(tasks.sumFileSizeByKbId("kb-a")).thenReturn(2048L);
        KbSpaceUsage usage = collector.collect("kb-a");
        assertEquals("kb-a", usage.kbId());
        assertEquals(3L, usage.documents());
        assertEquals(42L, usage.chunks());
        assertEquals(2048L, usage.storageBytes());
        assertEquals("task-fallback", usage.storageSource());
    }

    @Test
    void collectReturnsZeroWhenNoStorageSource() {
        when(minioProvider.getIfAvailable()).thenReturn(null);
        when(taskProvider.getIfAvailable()).thenReturn(null);
        KbSpaceUsage usage = collector.collect("kb-a");
        assertEquals(0L, usage.storageBytes());
        assertEquals("none", usage.storageSource());
    }

    @Test
    void minioFailureFallsBackToTaskTable() throws Exception {
        MinioClient client = Mockito.mock(MinioClient.class);
        when(minioProvider.getIfAvailable()).thenReturn(client);
        when(client.listObjects(any())).thenThrow(new RuntimeException("minio down"));
        KbImportTaskRepository tasks = Mockito.mock(KbImportTaskRepository.class);
        when(taskProvider.getIfAvailable()).thenReturn(tasks);
        when(tasks.sumFileSizeByKbId("kb-a")).thenReturn(777L);
        KbSpaceMetricCollector.Storage storage = collector.storageOf("kb-a");
        assertEquals(777L, storage.bytes());
        assertEquals("task-fallback", storage.source());
    }
}
