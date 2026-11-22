package com.rag.kb.recycle;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RecycleProperties;
import com.rag.kb.entity.KbDocSnapshotEntity;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import com.rag.kb.recycle.dto.SnapshotVO;
import com.rag.kb.repository.KbDocSnapshotRepository;
import com.rag.rag.config.MinioProperties;
import io.minio.CopyObjectArgs;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P18 版本快照单测（门禁③）：独立 MinIO 路径、版本推进、数量上限裁剪、回滚物化、硬删清理。
 * Milvus/BM25/MinIO 全部 Mock，不依赖真实实例。
 */
class KbDocSnapshotServiceTest {

    private KbDocSnapshotRepository snapshotRepository;
    private DocumentRepository documentRepository;
    private MinioClient minioClient;
    private RecycleProperties properties;
    private RecycleAuditPublisher auditPublisher;
    private KbDocSnapshotService service;

    @BeforeEach
    void setUp() {
        snapshotRepository = mock(KbDocSnapshotRepository.class);
        documentRepository = mock(DocumentRepository.class);
        minioClient = mock(MinioClient.class);
        MinioProperties minioProperties = mock(MinioProperties.class);
        properties = new RecycleProperties();
        auditPublisher = mock(RecycleAuditPublisher.class);
        service = new KbDocSnapshotService(snapshotRepository, documentRepository, minioClient,
                minioProperties, properties, auditPublisher);
        when(minioProperties.getBucket()).thenReturn("rag-docs");
        when(snapshotRepository.findByDocIdOrderByVersionDesc(9L)).thenReturn(List.of());
        when(snapshotRepository.findFirstByDocIdOrderByVersionDesc(9L)).thenReturn(Optional.empty());
        when(documentRepository.save(any(DocEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private DocEntity doc() {
        DocEntity doc = new DocEntity();
        doc.setDocId(9L);
        doc.setOwnerId("alice");
        doc.setKbId("kb-alice");
        doc.setFilename("员工手册.txt");
        doc.setFilePath("kb/kb-alice/9/v1.txt");
        doc.setCurrentVersion(1);
        return doc;
    }

    @Test
    @DisplayName("快照开关关闭 → capture 返回 null 且不复制对象")
    void captureSkippedWhenDisabled() throws Exception {
        properties.setSnapshotEnabled(false);

        assertNull(service.capture(doc(), "OVERWRITE", "alice", "t-1"));
        verify(minioClient, never()).copyObject(any(CopyObjectArgs.class));
    }

    @Test
    @DisplayName("文档无源文件路径 → 跳过快照")
    void captureSkippedWithoutSource() {
        DocEntity doc = doc();
        doc.setFilePath(null);

        assertNull(service.capture(doc, "OVERWRITE", "alice", "t-2"));
    }

    @Test
    @DisplayName("capture 成功：独立快照路径 + 版本推进 + 审计 SNAPSHOT_CREATED")
    void captureWritesSnapshotAndAdvancesVersion() throws Exception {
        DocEntity doc = doc();
        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn(128L);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(stat);

        SnapshotVO vo = service.capture(doc, "OVERWRITE", "alice", "t-3");

        assertNotNull(vo);
        assertEquals(1, vo.getVersion());
        assertTrue(vo.getObjectName().startsWith("kb/kb-alice/9/snapshots/v1-"),
                "快照必须在独立路径，不覆盖源文件: " + vo.getObjectName());
        assertEquals(128L, vo.getFileSize());
        assertEquals(2, doc.getCurrentVersion());
        verify(minioClient).copyObject(any(CopyObjectArgs.class));
        verify(snapshotRepository).save(any(KbDocSnapshotEntity.class));
        verify(auditPublisher).publish(eq(ImportAuditStatus.SNAPSHOT_CREATED), eq("alice"), eq("t-3"),
                eq("kb-alice"), eq(9L), anyString(), anyLong());
    }

    @Test
    @DisplayName("capture 复制失败 → BizException（不写快照行）")
    void captureFailureThrows() throws Exception {
        doThrow(new RuntimeException("minio down")).when(minioClient).copyObject(any(CopyObjectArgs.class));

        assertThrows(BizException.class, () -> service.capture(doc(), "OVERWRITE", "alice", "t-4"));
        verify(snapshotRepository, never()).save(any(KbDocSnapshotEntity.class));
    }

    @Test
    @DisplayName("快照不存在 → materialize 抛 BizException")
    void materializeMissingSnapshot() {
        when(snapshotRepository.findBySnapshotIdAndDocId(1L, 9L)).thenReturn(Optional.empty());

        assertThrows(BizException.class, () -> service.materialize(doc(), 1L, "alice"));
    }

    @Test
    @DisplayName("materialize 成功：复制为 rollback 新对象并更新文档 filePath")
    void materializeCopiesToRollbackPath() throws Exception {
        DocEntity doc = doc();
        KbDocSnapshotEntity snapshot = new KbDocSnapshotEntity();
        snapshot.setSnapshotId(7L);
        snapshot.setDocId(9L);
        snapshot.setKbId("kb-alice");
        snapshot.setVersion(2);
        snapshot.setObjectName("kb/kb-alice/9/snapshots/v2-1/员工手册.txt");
        snapshot.setFilename("员工手册.txt");
        when(snapshotRepository.findBySnapshotIdAndDocId(7L, 9L)).thenReturn(Optional.of(snapshot));
        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn(256L);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(stat);

        KbDocSnapshotService.Materialized materialized = service.materialize(doc, 7L, "alice");

        assertEquals(2, materialized.version());
        assertEquals(256L, materialized.fileSize());
        assertTrue(materialized.objectName().startsWith("kb/kb-alice/9/rollback/v2-"));
        assertEquals(materialized.objectName(), doc.getFilePath());
        assertEquals(3, doc.getCurrentVersion());
    }

    @Test
    @DisplayName("purgeAll 删除全部快照对象与行，返回条数")
    void purgeAllRemovesObjectsAndRows() throws Exception {
        KbDocSnapshotEntity a = new KbDocSnapshotEntity();
        a.setSnapshotId(1L);
        a.setObjectName("kb/kb-alice/9/snapshots/v1-a/f.txt");
        KbDocSnapshotEntity b = new KbDocSnapshotEntity();
        b.setSnapshotId(2L);
        b.setObjectName("kb/kb-alice/9/snapshots/v2-b/f.txt");
        when(snapshotRepository.findByDocId(9L)).thenReturn(List.of(a, b));

        int removed = service.purgeAll(9L);

        assertEquals(2, removed);
        verify(minioClient, org.mockito.Mockito.times(2)).removeObject(any(io.minio.RemoveObjectArgs.class));
        verify(snapshotRepository).deleteAll(anyList());
    }
}
