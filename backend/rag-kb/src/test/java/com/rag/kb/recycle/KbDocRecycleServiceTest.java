package com.rag.kb.recycle;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RecycleProperties;
import com.rag.kb.index.DualIndexCleaner;
import com.rag.kb.pipeline.KbImportPipelineService;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import com.rag.kb.recycle.dto.RecycleItemVO;
import com.rag.kb.repository.KbDocSnapshotRepository;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.rag.doc.DocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P18 回收站主服务单测（门禁①②④⑤⑦）：
 * 软删/恢复/硬删/清理重试/回收站列表/状态，DocService 与双索引全部 Mock（Stub 不依赖真实实例）。
 */
class KbDocRecycleServiceTest {

    private RecycleProperties properties;
    private DocumentRepository documentRepository;
    private KbImportTaskRepository taskRepository;
    private KbDocSnapshotService snapshotService;
    private KbDocSnapshotRepository snapshotRepository;
    private DualIndexCleaner indexCleaner;
    private KbSpaceGuard spaceGuard;
    private RecycleAuditPublisher auditPublisher;
    private DocService docService;
    private KbImportPipelineService importPipeline;
    private KbDocRecycleService service;

    @BeforeEach
    void setUp() {
        properties = new RecycleProperties();
        documentRepository = mock(DocumentRepository.class);
        taskRepository = mock(KbImportTaskRepository.class);
        snapshotService = mock(KbDocSnapshotService.class);
        snapshotRepository = mock(KbDocSnapshotRepository.class);
        indexCleaner = mock(DualIndexCleaner.class);
        spaceGuard = mock(KbSpaceGuard.class);
        auditPublisher = mock(RecycleAuditPublisher.class);
        docService = mock(DocService.class);
        importPipeline = mock(KbImportPipelineService.class);
        service = new KbDocRecycleService(properties, documentRepository, taskRepository, snapshotService,
                snapshotRepository, indexCleaner, spaceGuard, auditPublisher, docService, importPipeline);

        when(spaceGuard.resolveKbId(any(), anyString())).thenReturn("kb-alice");
        when(documentRepository.save(any(DocEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(taskRepository.findByDocIdAndStatusIn(anyLong(), any())).thenReturn(List.of());
        when(indexCleaner.clean(anyLong())).thenReturn(new DualIndexCleaner.CleanResult(true, true, null));
    }

    private DocEntity doc(boolean deleted) {
        DocEntity doc = new DocEntity();
        doc.setDocId(9L);
        doc.setOwnerId("alice");
        doc.setTitle("员工手册.txt");
        doc.setFilename("员工手册.txt");
        doc.setFilePath("kb/kb-alice/9/v1.txt");
        doc.setStatus("PROCESSED");
        doc.setChunkCount(2);
        doc.setCurrentVersion(1);
        doc.setCleanState("CLEAN");
        if (deleted) {
            doc.setDeletedAt(LocalDateTime.now().minusHours(1));
            doc.setDeletedBy("alice");
        }
        return doc;
    }

    @Test
    @DisplayName("总开关关闭 → 软删直接拒绝（503 语义）")
    void disabledRejectsSoftDelete() {
        properties.setEnabled(false);

        BizException ex = assertThrows(BizException.class, () -> service.softDelete(9L, "kb-alice", "alice"));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        verify(docService, never()).softDelete(anyLong(), anyString());
    }

    @Test
    @DisplayName("软删成功 → 调 DocService（owner 身份）+ 审计 RECYCLED + cleanState=CLEAN")
    void softDeleteWritesAuditAndKeepsCleanState() {
        DocEntity doc = doc(false);
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));

        RecycleItemVO vo = service.softDelete(9L, "kb-alice", "alice");

        assertEquals("kb-alice", vo.getKbId());
        verify(docService).softDelete(9L, "alice");
        verify(auditPublisher).publish(eq(ImportAuditStatus.RECYCLED), eq("alice"), anyString(),
                eq("kb-alice"), eq(9L), anyString(), anyLong());
        assertEquals("CLEAN", doc.getCleanState());
    }

    @Test
    @DisplayName("软删清理失败 → 标 CLEAN_FAILED + 审计 CLEAN_FAILED + 异常上抛")
    void softDeleteFailureMarksCleanFailed() {
        DocEntity doc = doc(false);
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));
        doThrow(new BizException(ErrorCode.DOC_SOFT_DELETE_FAILED, "milvus down"))
                .when(docService).softDelete(9L, "alice");

        assertThrows(BizException.class, () -> service.softDelete(9L, "kb-alice", "alice"));
        assertEquals("CLEAN_FAILED", doc.getCleanState());
        assertTrue(doc.getCleanError().contains("软删清理失败"));
        verify(auditPublisher).publish(eq(ImportAuditStatus.CLEAN_FAILED), eq("alice"), anyString(),
                eq("kb-alice"), eq(9L), anyString(), anyLong());
    }

    @Test
    @DisplayName("文档已在回收站 → 软删幂等，不重复清索引")
    void softDeleteIsIdempotent() {
        DocEntity doc = doc(true);
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));

        RecycleItemVO vo = service.softDelete(9L, "kb-alice", "alice");

        assertEquals(9L, vo.getDocId());
        verify(docService, never()).softDelete(anyLong(), anyString());
    }

    @Test
    @DisplayName("导入中的文档禁止删除（P17 状态机保护）")
    void processingDocRejected() {
        DocEntity doc = doc(false);
        doc.setStatus("PROCESSING");
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));

        BizException ex = assertThrows(BizException.class, () -> service.softDelete(9L, "kb-alice", "alice"));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        verify(docService, never()).softDelete(anyLong(), anyString());
    }

    @Test
    @DisplayName("恢复成功 → 调 DocService.restore + 审计 RESTORED")
    void restoreWritesAudit() {
        DocEntity doc = doc(true);
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));

        service.restore(9L, "kb-alice", "alice");

        verify(docService).restore(9L, "alice");
        verify(auditPublisher).publish(eq(ImportAuditStatus.RESTORED), eq("alice"), anyString(),
                eq("kb-alice"), eq(9L), anyString(), anyLong());
    }

    @Test
    @DisplayName("未进回收站直接硬删 → BAD_REQUEST")
    void purgeRequiresRecycledDoc() {
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc(false)));

        BizException ex = assertThrows(BizException.class, () -> service.purge(9L, "kb-alice", "alice"));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        verify(docService, never()).purge(anyLong(), any());
    }

    @Test
    @DisplayName("硬删时索引清理失败 → CLEAN_FAILED + CLEAN_FAILED 审计 + 不删元数据")
    void purgeFailureKeepsMetadata() {
        DocEntity doc = doc(true);
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));
        when(indexCleaner.clean(9L))
                .thenReturn(new DualIndexCleaner.CleanResult(true, false, "BM25 清理失败: locked"));

        BizException ex = assertThrows(BizException.class, () -> service.purge(9L, "kb-alice", "alice"));

        assertEquals(ErrorCode.DOC_PURGE_FAILED, ex.getErrorCode());
        assertEquals("CLEAN_FAILED", doc.getCleanState());
        assertTrue(doc.getCleanError().contains("BM25 清理失败"));
        verify(docService, never()).purge(anyLong(), any());
        verify(auditPublisher).publish(eq(ImportAuditStatus.CLEAN_FAILED), eq("alice"), anyString(),
                eq("kb-alice"), eq(9L), anyString(), anyLong());
    }

    @Test
    @DisplayName("硬删成功 → 快照清理 + 系统身份删元数据 + 审计 PURGED")
    void purgeSucceedsAfterDualClean() {
        DocEntity doc = doc(true);
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));
        when(snapshotService.purgeAll(9L)).thenReturn(2);

        Map<String, Object> result = service.purge(9L, "kb-alice", "alice");

        assertEquals(9L, result.get("docId"));
        assertEquals(2, result.get("snapshotsRemoved"));
        verify(indexCleaner).clean(9L);
        verify(snapshotService).purgeAll(9L);
        verify(docService).purge(eq(9L), isNull());
        verify(auditPublisher).publish(eq(ImportAuditStatus.PURGED), eq("alice"), anyString(),
                eq("kb-alice"), eq(9L), anyString(), anyLong());
        assertEquals(1L, service.status().get("purgedTotal"));
    }

    @Test
    @DisplayName("清理重试成功 → cleanState 复位 CLEAN + 审计 CLEAN_RETRY")
    void cleanRetryResetsState() {
        DocEntity doc = doc(true);
        doc.setCleanState("CLEAN_FAILED");
        doc.setCleanError("old error");
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));

        RecycleItemVO vo = service.cleanRetry(9L, "kb-alice", "alice");

        assertEquals("CLEAN", vo.getCleanState());
        verify(auditPublisher).publish(eq(ImportAuditStatus.CLEAN_RETRY), eq("alice"), anyString(),
                eq("kb-alice"), eq(9L), anyString(), anyLong());
    }

    @Test
    @DisplayName("清理重试仍失败 → CLEAN_FAILED + 抛 DOC_PURGE_FAILED")
    void cleanRetryFailureRejected() {
        DocEntity doc = doc(true);
        doc.setCleanState("CLEAN_FAILED");
        when(documentRepository.findById(9L)).thenReturn(Optional.of(doc));
        when(indexCleaner.clean(9L))
                .thenReturn(new DualIndexCleaner.CleanResult(false, false, "both down"));

        assertThrows(BizException.class, () -> service.cleanRetry(9L, "kb-alice", "alice"));
        assertEquals("CLEAN_FAILED", doc.getCleanState());
    }

    @Test
    @DisplayName("定时 TTL 关闭 → 一批 0 条")
    void ttlBatchSkippedWhenCleanDisabled() {
        properties.setCleanEnabled(false);

        assertEquals(0, service.purgeExpiredBatch());
        verify(documentRepository, never()).findByDeletedAtIsNotNullAndDeletedAtBeforeOrderByDeletedAtAsc(
                any(), any(Pageable.class));
    }

    @Test
    @DisplayName("定时 TTL 到期 → 逐篇硬删并返回成功条数")
    void ttlBatchPurgesExpired() {
        DocEntity doc = doc(true);
        when(documentRepository.findByDeletedAtIsNotNullAndDeletedAtBeforeOrderByDeletedAtAsc(
                any(), any(Pageable.class))).thenReturn(List.of(doc));

        assertEquals(1, service.purgeExpiredBatch());
        verify(docService).purge(eq(9L), isNull());
    }

    @Test
    @DisplayName("status 暴露开关与计数（供 /api/kb/recycle/status 自检）")
    void statusExposesSwitches() {
        when(documentRepository.countByDeletedAtIsNotNull()).thenReturn(3L);
        when(documentRepository.countByCleanState("CLEAN_FAILED")).thenReturn(1L);

        Map<String, Object> status = service.status();

        assertEquals(true, status.get("enabled"));
        assertEquals(604800L, status.get("ttlSeconds"));
        assertEquals(3L, status.get("recycledTotal"));
        assertEquals(1L, status.get("cleanFailedTotal"));
        assertEquals("kb-recycle", status.get("toolName"));
    }
}
