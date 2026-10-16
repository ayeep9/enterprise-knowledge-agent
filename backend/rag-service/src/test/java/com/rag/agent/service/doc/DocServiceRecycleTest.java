package com.rag.agent.service.doc;

import com.rag.agent.common.BizException;
import com.rag.agent.common.ErrorCode;
import com.rag.agent.config.MinioProperties;
import com.rag.agent.config.RecycleProperties;
import com.rag.agent.entity.DocEntity;
import com.rag.agent.entity.OutboxEntity;
import com.rag.agent.repository.DocPermissionRepository;
import com.rag.agent.repository.DocumentRepository;
import com.rag.agent.repository.OutboxRepository;
import com.rag.agent.service.embedding.EmbeddingClient;
import com.rag.agent.service.obs.BadCaseService;
import com.rag.agent.service.parser.DocParser;
import com.rag.agent.service.parser.TextChunker;
import com.rag.agent.service.retrieve.Bm25Index;
import com.rag.agent.service.vector.MilvusVectorStore;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3 项9：DocService 删除一致性单元测试（全 mock，不依赖真实 MySQL/Milvus/MinIO）。
 * 覆盖：
 *   - 软删除：outbox PENDING→SUCCEEDED、Milvus/BM25 清理、MinIO 保留；
 *   - 软删除失败路径：outbox FAILED + bad case 留痕；
 *   - restore：重新索引（mock embedding）后 deleted_at=NULL、outbox RESTORE SUCCEEDED；
 *   - purge：MinIO 对象 + 权限行 + MySQL 行全清；
 *   - 保留期逻辑：purgeExpiredRecycle 按 cutoff 清理过期文档。
 */
class DocServiceRecycleTest {

    /** 被测服务 */
    private DocService service;

    private DocumentRepository docRepo;
    private DocPermissionRepository permRepo;
    private OutboxRepository outboxRepo;
    private MinioClient minioClient;
    private DocParser parser;
    private TextChunker chunker;
    private EmbeddingClient embeddingClient;
    private MilvusVectorStore vectorStore;
    private Bm25Index bm25Index;
    private UploadValidator uploadValidator;
    private BadCaseService badCase;

    /**
     * 装配全部 mock 依赖（事务管理器用 mock：TransactionTemplate 回调同步执行，
     * commit/rollback 在 mock 上为空操作，足以验证业务逻辑）。
     */
    @BeforeEach
    void setUp() {
        docRepo = mock(DocumentRepository.class);
        permRepo = mock(DocPermissionRepository.class);
        outboxRepo = mock(OutboxRepository.class);
        minioClient = mock(MinioClient.class);
        parser = mock(DocParser.class);
        chunker = mock(TextChunker.class);
        embeddingClient = mock(EmbeddingClient.class);
        vectorStore = mock(MilvusVectorStore.class);
        bm25Index = mock(Bm25Index.class);
        uploadValidator = mock(UploadValidator.class);
        badCase = mock(BadCaseService.class);
        // outbox save 回显（模拟 JPA：set id）
        when(outboxRepo.save(any(OutboxEntity.class))).thenAnswer(inv -> {
            OutboxEntity o = inv.getArgument(0);
            if (o.getId() == null) {
                o.setId(99L);
            }
            return o;
        });
        service = new DocService(docRepo, permRepo, outboxRepo, minioClient, new MinioProperties(),
                parser, chunker, embeddingClient, vectorStore, bm25Index, uploadValidator,
                new RecycleProperties(), badCase, mock(PlatformTransactionManager.class));
    }

    /** 构造一篇未删除的文档实体。 */
    private DocEntity activeDoc(long docId, String owner) {
        DocEntity d = new DocEntity();
        d.setDocId(docId);
        d.setTitle("测试文档" + docId);
        d.setFilename("test.txt");
        d.setOwnerId(owner);
        d.setFilePath("obj/test-" + docId + ".txt");
        d.setStatus("PROCESSED");
        d.setChunkCount(2);
        d.setCreatedAt(LocalDateTime.now().minusDays(10));
        return d;
    }

    /**
     * 软删除成功路径：置 deleted_at、清理 Milvus/BM25、MinIO 不动、outbox SOFT_DELETE→SUCCEEDED。
     */
    @Test
    void softDelete_succeeds_removesFromSearch_keepsMinio() throws Exception {
        DocEntity doc = activeDoc(7L, "alice");
        when(docRepo.findById(7L)).thenReturn(Optional.of(doc));

        service.softDelete(7L, "alice");

        // 软删标记已置
        assertNotNull(doc.getDeletedAt(), "应写入 deleted_at");
        assertEquals("alice", doc.getDeletedBy());
        // 外部检索资源已清理
        verify(vectorStore).deleteByDocId(7L);
        verify(bm25Index).removeByDocId(7L);
        // MinIO 原文件保留（恢复用）
        verify(minioClient, never()).removeObject(any());
        // outbox 状态机：SOFT_DELETE → SUCCEEDED
        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo, times(2)).save(cap.capture());
        OutboxEntity last = cap.getValue();
        assertEquals(OutboxEntity.OP_SOFT_DELETE, last.getOperation());
        assertEquals(OutboxEntity.STATE_SUCCEEDED, last.getState());
    }

    /**
     * 软删除外部资源清理失败：outbox FAILED + bad case + 抛业务异常。
     */
    @Test
    void softDelete_externalFails_outboxFailedAndBadCase() {
        DocEntity doc = activeDoc(8L, "alice");
        when(docRepo.findById(8L)).thenReturn(Optional.of(doc));
        doThrow(new RuntimeException("milvus down")).when(vectorStore).deleteByDocId(8L);

        BizException ex = assertThrows(BizException.class, () -> service.softDelete(8L, "alice"));
        assertTrue(ex.getMessage().contains("milvus down"));
        // A1：软删失败必须用独立错误码 DOC_SOFT_DELETE_FAILED（不再复用 DOC_UPLOAD_FAILED）
        assertEquals(ErrorCode.DOC_SOFT_DELETE_FAILED, ex.getErrorCode(),
                "软删失败应抛 DOC_SOFT_DELETE_FAILED");

        // outbox 最终为 FAILED
        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo, times(2)).save(cap.capture());
        assertEquals(OutboxEntity.STATE_FAILED, cap.getValue().getState());
        assertNotNull(cap.getValue().getErrorMsg());
        // bad case 留痕
        verify(badCase).recordToolError(any(), any());
    }

    /**
     * 恢复流程：mock embedding，恢复后 deleted_at=NULL、Milvus/BM25 重建、outbox RESTORE→SUCCEEDED。
     */
    @Test
    void restore_reindexes_andBecomesVisible() throws Exception {
        DocEntity doc = activeDoc(9L, "alice");
        doc.setDeletedAt(LocalDateTime.now().minusDays(1));
        doc.setDeletedBy("alice");
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc));
        // 恢复所需的 MinIO 回读链路：解析→分片→embedding（全部 mock）
        when(minioClient.getObject(any())).thenReturn(mock(GetObjectResponse.class));
        when(parser.parseToString(any(), eq("test.txt"))).thenReturn("恢复后重新索引的正文");
        when(chunker.chunk("恢复后重新索引的正文")).thenReturn(List.of("片一", "片二"));
        when(embeddingClient.embed(anyList())).thenReturn(List.of(List.of(0.1f, 0.2f), List.of(0.3f, 0.4f)));

        service.restore(9L, "alice");

        // 可见性恢复
        assertNull(doc.getDeletedAt(), "恢复后 deleted_at 应为 NULL");
        assertNull(doc.getDeletedBy());
        // 重新索引
        verify(vectorStore).insertChunks(anyList());
        verify(bm25Index).indexRows(anyList());
        // outbox RESTORE → SUCCEEDED
        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo, times(2)).save(cap.capture());
        OutboxEntity last = cap.getValue();
        assertEquals(OutboxEntity.OP_RESTORE, last.getOperation());
        assertEquals(OutboxEntity.STATE_SUCCEEDED, last.getState());
    }

    /**
     * 恢复非回收站文档 → 业务异常（幂等保护）。
     */
    @Test
    void restore_notInRecycle_throws() {
        DocEntity doc = activeDoc(10L, "alice"); // deletedAt=null
        when(docRepo.findById(10L)).thenReturn(Optional.of(doc));
        assertThrows(BizException.class, () -> service.restore(10L, "alice"));
        verify(outboxRepo, never()).save(any());
    }

    /**
     * purge：删 MinIO 对象 + 权限行 + MySQL 行，outbox PURGE→SUCCEEDED。
     */
    @Test
    void purge_deletesEverything() throws Exception {
        DocEntity doc = activeDoc(11L, "alice");
        doc.setDeletedAt(LocalDateTime.now().minusDays(8));
        when(docRepo.findById(11L)).thenReturn(Optional.of(doc));

        service.purge(11L, "alice");

        verify(minioClient).removeObject(any());
        verify(permRepo).deleteByDocId(11L);
        verify(docRepo).delete(doc);
        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo, times(2)).save(cap.capture());
        assertEquals(OutboxEntity.OP_PURGE, cap.getValue().getOperation());
        assertEquals(OutboxEntity.STATE_SUCCEEDED, cap.getValue().getState());
    }

    /**
     * 保留期逻辑：purgeExpiredRecycle 交给过期文档逐个 purge（系统调用，owner=null）。
     */
    @Test
    void purgeExpired_purgesOnlyDocsOlderThanRetention() throws Exception {
        DocEntity expired = activeDoc(12L, "alice");
        expired.setDeletedAt(LocalDateTime.now().minusDays(8)); // 超过默认 7 天
        when(docRepo.findByDeletedAtIsNotNullAndDeletedAtBefore(any()))
                .thenReturn(List.of(expired));
        when(docRepo.findById(12L)).thenReturn(Optional.of(expired));

        int purged = service.purgeExpiredRecycle();

        assertEquals(1, purged);
        verify(docRepo).delete(expired);
        verify(minioClient).removeObject(any());
    }

    // ==================================================================
    // A1：独立错误码（DOC_SOFT_DELETE_FAILED / DOC_RESTORE_FAILED / DOC_PURGE_FAILED）
    // ==================================================================

    /**
     * A1：恢复失败（MinIO 回读/reindex 链路抛错）→ 错误码必须是 DOC_RESTORE_FAILED。
     */
    @Test
    void restore_externalFails_usesRestoreErrorCode() throws Exception {
        DocEntity doc = activeDoc(21L, "alice");
        doc.setDeletedAt(LocalDateTime.now().minusHours(1));
        when(docRepo.findById(21L)).thenReturn(Optional.of(doc));
        // MinIO 回读即失败
        when(minioClient.getObject(any())).thenThrow(new RuntimeException("minio down"));

        BizException ex = assertThrows(BizException.class, () -> service.restore(21L, "alice"));
        assertEquals(ErrorCode.DOC_RESTORE_FAILED, ex.getErrorCode());
        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo, atLeastOnce()).save(cap.capture());
        assertEquals(OutboxEntity.STATE_FAILED, cap.getValue().getState());
    }

    /**
     * A1：彻底删除失败（MinIO removeObject 抛错）→ 错误码必须是 DOC_PURGE_FAILED。
     */
    @Test
    void purge_externalFails_usesPurgeErrorCode() throws Exception {
        DocEntity doc = activeDoc(22L, "alice");
        doc.setDeletedAt(LocalDateTime.now().minusDays(8));
        when(docRepo.findById(22L)).thenReturn(Optional.of(doc));
        doThrow(new RuntimeException("minio down")).when(minioClient)
                .removeObject(any());

        BizException ex = assertThrows(BizException.class, () -> service.purge(22L, "alice"));
        assertEquals(ErrorCode.DOC_PURGE_FAILED, ex.getErrorCode());
    }

    /**
     * A2：compensate(SOFT_DELETE) 幂等——重复调用只调 Milvus/BM25 清理，不抛错。
     */
    @Test
    void compensate_softDelete_isIdempotent() throws Exception {
        DocEntity doc = activeDoc(31L, "alice");
        doc.setDeletedAt(LocalDateTime.now().minusHours(1));
        when(docRepo.findById(31L)).thenReturn(Optional.of(doc));
        OutboxEntity o = new OutboxEntity();
        o.setDocId(31L);
        o.setOperation(OutboxEntity.OP_SOFT_DELETE);

        service.compensate(o);
        service.compensate(o); // 第二次重复执行，不报错

        verify(vectorStore, times(2)).deleteByDocId(31L);
        verify(bm25Index, times(2)).removeByDocId(31L);
    }

    /**
     * A2：compensate(PURGE) 文档已删除（findById 空）→ 视为成功，不抛错（404 幂等）。
     */
    @Test
    void compensate_purge_alreadyGone_treatedAsSuccess() throws Exception {
        when(docRepo.findById(32L)).thenReturn(Optional.empty());
        OutboxEntity o = new OutboxEntity();
        o.setDocId(32L);
        o.setOperation(OutboxEntity.OP_PURGE);

        service.compensate(o); // 不应抛
        verify(permRepo).deleteByDocId(32L);
        verify(docRepo, never()).delete(any());
    }
}
