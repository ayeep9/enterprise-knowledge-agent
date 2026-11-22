package com.rag.kb.pipeline;

import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocPermissionRepository;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.config.ImportProperties;
import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.mq.ImportTaskMessage;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.rag.config.MinioProperties;
import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.ingest.IngestDedupService;
import com.rag.rag.parser.DocParser;
import com.rag.rag.parser.TextChunker;
import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.vector.MilvusVectorStore;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P17 导入任务处理单测（门禁①②③）：完整状态流转、可重试、重试耗尽进死信、不可重试直接 FAILED。
 * 全部使用 Mock 组件，不依赖真实 RabbitMQ / MinIO / Ollama。
 */
class ImportTaskProcessorTest {

    private ImportProperties props;
    private ImportExceptionClassifier classifier;
    private ImportRetryPolicy retryPolicy;
    private KbImportTaskRepository taskRepository;
    private DocumentRepository documentRepository;
    private DocPermissionRepository permissionRepository;
    private MinioClient minioClient;
    private MinioProperties minioProperties;
    private DocParser parser;
    private TextChunker chunker;
    private IngestDedupService dedup;
    private EmbeddingClient embeddingClient;
    private MilvusVectorStore vectorStore;
    private Bm25Index bm25Index;
    private ImportAuditPublisher audit;
    private ImportTaskProcessor processor;

    @BeforeEach
    void setUp() {
        props = new ImportProperties();
        props.setMaxRetry(3);
        props.setRetryBackoffMs(3000);
        props.setMaxBackoffMs(60000);
        props.setDeadLetterEnabled(true);
        classifier = new ImportExceptionClassifier();
        retryPolicy = new ImportRetryPolicy(props);
        taskRepository = mock(KbImportTaskRepository.class);
        documentRepository = mock(DocumentRepository.class);
        permissionRepository = mock(DocPermissionRepository.class);
        minioClient = mock(MinioClient.class);
        minioProperties = mock(MinioProperties.class);
        parser = mock(DocParser.class);
        chunker = mock(TextChunker.class);
        dedup = mock(IngestDedupService.class);
        embeddingClient = mock(EmbeddingClient.class);
        vectorStore = mock(MilvusVectorStore.class);
        bm25Index = mock(Bm25Index.class);
        audit = mock(ImportAuditPublisher.class);
        processor = new ImportTaskProcessor(props, classifier, retryPolicy, taskRepository,
                documentRepository, permissionRepository, minioClient, minioProperties, parser, chunker,
                dedup, embeddingClient, vectorStore, bm25Index, audit);
    }

    private KbImportTaskEntity task() {
        KbImportTaskEntity t = new KbImportTaskEntity();
        t.setId(1L);
        t.setKbId("kb-alice");
        t.setOwnerId("alice");
        t.setFilename("手册.txt");
        t.setTitle("员工手册");
        t.setObjectName("kb/kb-alice/1/手册.txt");
        t.setTraceId("trace-1");
        t.setStatus(ImportTaskStatus.UPLOADED);
        return t;
    }

    private KbImportTaskEntity stubTask() {
        KbImportTaskEntity t = task();
        when(taskRepository.findById(1L)).thenReturn(Optional.of(t));
        when(taskRepository.save(any(KbImportTaskEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(minioProperties.getBucket()).thenReturn("rag-docs");
        when(documentRepository.save(any(DocEntity.class))).thenAnswer(inv -> {
            DocEntity d = inv.getArgument(0);
            if (d.getDocId() == null) {
                d.setDocId(10L);
            }
            return d;
        });
        return t;
    }

    private void stubPipeline() throws Exception {
        when(minioProperties.getBucket()).thenReturn("rag-docs");
        when(minioClient.getObject(any(GetObjectArgs.class)))
                .thenReturn(mock(io.minio.GetObjectResponse.class));
        when(parser.parseToString(any(), eq("手册.txt"))).thenReturn("第一段。第二段。");
        List<String> chunks = new ArrayList<>(List.of("第一段。", "第二段。"));
        when(chunker.chunk(anyString())).thenReturn(chunks);
        when(dedup.enabled()).thenReturn(true);
        when(dedup.foldChunks(anyList())).thenReturn(new IngestDedupService.FoldResult(
                List.of(new IngestDedupService.FoldedChunk(0, "第一段。"),
                        new IngestDedupService.FoldedChunk(1, "第二段。")), 0));
        when(embeddingClient.embed(anyList())).thenReturn(List.of(List.of(0.1f), List.of(0.2f)));
        when(permissionRepository.findAll()).thenReturn(List.of());
        when(dedup.chunkHash(anyString())).thenReturn("chunk-hash");
        when(dedup.documentHash(anyString())).thenReturn("doc-hash");
    }

    @Test
    @DisplayName("正常流转：解析 → 分片 → 向量化 → Milvus+BM25 → SUCCESS")
    void successFlow() throws Exception {
        KbImportTaskEntity t = stubTask();
        stubPipeline();

        ImportResult result = processor.handle(new ImportTaskMessage(1L, "kb-alice", "trace-1", 0, "手册.txt"));

        assertEquals(ImportResult.ImportOutcome.SUCCESS, result.outcome());
        assertEquals(ImportTaskStatus.SUCCESS, t.getStatus());
        assertEquals(2, t.getChunkDone());
        assertEquals(10L, t.getDocId());
        verify(vectorStore).insertChunks(anyList());
        verify(bm25Index).indexRows(anyList());
        verify(permissionRepository).save(any());
        verify(audit).publish(eq(com.rag.agent.toolkit.audit.ImportAuditStatus.SUCCESS), eq("alice"),
                eq("trace-1"), eq(1L), eq("kb-alice"), anyString(), anyLong());
    }

    @Test
    @DisplayName("可重试异常：状态回 UPLOADED + 退避 3000ms（门禁②）")
    void retryableFailureSchedulesRetry() throws Exception {
        KbImportTaskEntity t = stubTask();
        stubPipeline();
        when(embeddingClient.embed(anyList())).thenThrow(new IllegalStateException("模型超时"));

        ImportResult result = processor.handle(new ImportTaskMessage(1L, "kb-alice", "trace-1", 0, "手册.txt"));

        assertEquals(ImportResult.ImportOutcome.RETRY, result.outcome());
        assertEquals(3000, result.backoffMs());
        assertEquals(ImportTaskStatus.UPLOADED, t.getStatus());
        assertEquals(1, t.getRetryCount());
        verify(audit).publish(eq(com.rag.agent.toolkit.audit.ImportAuditStatus.RETRY), anyString(),
                anyString(), anyLong(), anyString(), anyString(), anyLong());
        verify(vectorStore, never()).insertChunks(anyList());
    }

    @Test
    @DisplayName("重试耗尽：转 DEAD 并写死信审计（门禁②）")
    void exhaustedRetriesGoToDead() throws Exception {
        KbImportTaskEntity t = stubTask();
        stubPipeline();
        when(embeddingClient.embed(anyList())).thenThrow(new IllegalStateException("模型超时"));

        ImportResult result = processor.handle(new ImportTaskMessage(1L, "kb-alice", "trace-1", 2, "手册.txt"));

        assertEquals(ImportResult.ImportOutcome.DEAD, result.outcome());
        assertEquals(ImportTaskStatus.DEAD, t.getStatus());
        verify(audit).publish(eq(com.rag.agent.toolkit.audit.ImportAuditStatus.DEAD), anyString(),
                anyString(), anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("不可重试（文件损坏）：直接 FAILED，不排重试、不进死信")
    void nonRetryableFailureGoesFailed() throws Exception {
        KbImportTaskEntity t = stubTask();
        when(minioProperties.getBucket()).thenReturn("rag-docs");
        when(minioClient.getObject(any(GetObjectArgs.class)))
                .thenReturn(mock(io.minio.GetObjectResponse.class));
        when(parser.parseToString(any(), anyString())).thenThrow(new java.io.IOException("bad zip"));

        ImportResult result = processor.handle(new ImportTaskMessage(1L, "kb-alice", "trace-1", 0, "手册.txt"));

        assertEquals(ImportResult.ImportOutcome.FAILED, result.outcome());
        assertEquals("PARSE_FAILED", result.errorType());
        assertEquals(ImportTaskStatus.FAILED, t.getStatus());
        verify(audit).publish(eq(com.rag.agent.toolkit.audit.ImportAuditStatus.FAILED), anyString(),
                anyString(), anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("死信开关关闭：可重试异常也直接 FAILED（软回滚）")
    void deadLetterDisabledFailsFast() throws Exception {
        props.setDeadLetterEnabled(false);
        KbImportTaskEntity t = stubTask();
        stubPipeline();
        when(embeddingClient.embed(anyList())).thenThrow(new IllegalStateException("模型超时"));

        ImportResult result = processor.handle(new ImportTaskMessage(1L, "kb-alice", "trace-1", 0, "手册.txt"));

        assertEquals(ImportResult.ImportOutcome.FAILED, result.outcome());
        assertEquals(ImportTaskStatus.FAILED, t.getStatus());
    }

    @Test
    @DisplayName("幂等：已终态任务收到重复消息 → SKIPPED，不重复写向量")
    void terminalTaskSkipped() {
        KbImportTaskEntity t = task();
        t.setStatus(ImportTaskStatus.SUCCESS);
        when(taskRepository.findById(1L)).thenReturn(Optional.of(t));

        ImportResult result = processor.handle(new ImportTaskMessage(1L, "kb-alice", "trace-1", 0, "手册.txt"));

        assertEquals(ImportResult.ImportOutcome.SKIPPED, result.outcome());
        verify(vectorStore, never()).insertChunks(anyList());
        verify(taskRepository, never()).save(any());
    }

    @Test
    @DisplayName("任务不存在 → SKIPPED（不抛异常污染队列）")
    void missingTaskSkipped() {
        when(taskRepository.findById(9L)).thenReturn(Optional.empty());
        assertEquals(ImportResult.ImportOutcome.SKIPPED,
                processor.handle(new ImportTaskMessage(9L, "kb-alice", "t", 0, "x.txt")).outcome());
    }
}
