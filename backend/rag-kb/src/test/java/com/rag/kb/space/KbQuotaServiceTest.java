package com.rag.kb.space;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceQuotaEntity;
import com.rag.kb.repository.KbSpaceQuotaRepository;
import com.rag.kb.space.audit.SpaceAuditEvent;
import com.rag.kb.space.audit.SpaceAuditPublisher;
import com.rag.kb.space.metric.KbSpaceMetricCollector;
import com.rag.kb.space.metric.KbSpaceUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 空间配额服务单测：三项指标拦截、0=不限、排队放行、配额更新（P19 门禁③）。
 */
class KbQuotaServiceTest {

    private KbSpaceQuotaRepository quotaRepository;
    private KbSpaceMetricCollector metrics;
    private KbSpaceProperties properties;
    private SpaceAuditPublisher audit;
    private KbQuotaService service;

    @BeforeEach
    void setUp() {
        quotaRepository = Mockito.mock(KbSpaceQuotaRepository.class);
        metrics = Mockito.mock(KbSpaceMetricCollector.class);
        audit = Mockito.mock(SpaceAuditPublisher.class);
        properties = new KbSpaceProperties();
        service = new KbQuotaService(quotaRepository, metrics, properties, audit);
    }

    private KbSpaceQuotaEntity quota(int docs, int chunks, long bytes) {
        KbSpaceQuotaEntity q = new KbSpaceQuotaEntity();
        q.setKbId("kb-a");
        q.setMaxDocuments(docs);
        q.setMaxChunks(chunks);
        q.setMaxStorageBytes(bytes);
        return q;
    }

    private KbSpaceUsage usage(long docs, long chunks, long bytes) {
        return new KbSpaceUsage("kb-a", docs, chunks, bytes, "minio");
    }

    @Test
    void effectiveQuotaUsesGlobalDefaultsWhenNoRow() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.empty());
        KbSpaceQuotaEntity q = service.effectiveQuota("kb-a");
        assertEquals(1000, q.getMaxDocuments());
        assertEquals(100000, q.getMaxChunks());
        assertEquals(1073741824L, q.getMaxStorageBytes());
    }

    @Test
    void effectiveQuotaPrefersStoredRow() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(5, 50, 1024L)));
        KbSpaceQuotaEntity q = service.effectiveQuota("kb-a");
        assertEquals(5, q.getMaxDocuments());
        assertEquals(50, q.getMaxChunks());
        assertEquals(1024L, q.getMaxStorageBytes());
    }

    @Test
    void checkCanAddPassesWhenUnderAllLimits() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(10, 100, 1000L)));
        when(metrics.collect("kb-a")).thenReturn(usage(3, 20, 100L));
        service.checkCanAdd("kb-a", 1, 5, 10L, "alice", null);
        verify(audit, never()).publish(eq(SpaceAuditEvent.QUOTA_EXCEEDED), any(), any(), any(), any(), any(), any());
    }

    @Test
    void checkCanAddRejectsDocumentOverflow() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(2, 100, 0L)));
        when(metrics.collect("kb-a")).thenReturn(usage(2, 20, 100L));
        BizException ex = assertThrows(BizException.class,
                () -> service.checkCanAdd("kb-a", 1, 0, 0L, "alice", "t-1"));
        assertEquals(ErrorCode.SPACE_QUOTA_EXCEEDED.getCode(), ex.getErrorCode().getCode());
        assertTrue(ex.getMessage().contains("文档数配额已满"));
        verify(audit).publish(eq(SpaceAuditEvent.QUOTA_EXCEEDED), eq("alice"), eq("t-1"), eq("kb-a"),
                any(), eq("quota"), anyString());
    }

    @Test
    void checkCanAddRejectsChunkOverflow() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(10, 5, 0L)));
        when(metrics.collect("kb-a")).thenReturn(usage(1, 5, 100L));
        BizException ex = assertThrows(BizException.class,
                () -> service.checkCanAdd("kb-a", 1, 1, 0L, "alice", null));
        assertTrue(ex.getMessage().contains("分片数配额已满"));
    }

    @Test
    void checkCanAddRejectsStorageOverflow() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(0, 0, 1000L)));
        when(metrics.collect("kb-a")).thenReturn(usage(1, 1, 800L));
        BizException ex = assertThrows(BizException.class,
                () -> service.checkCanAdd("kb-a", 1, 0, 300L, "alice", null));
        assertTrue(ex.getMessage().contains("存储配额已满"));
    }

    @Test
    void zeroLimitMeansUnlimited() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(0, 0, 0L)));
        when(metrics.collect("kb-a")).thenReturn(usage(999999, 999999, 999999999L));
        service.checkCanAdd("kb-a", 100, 100, 1000L, "alice", null);
    }

    @Test
    void quotaDisabledSkipsEverything() {
        properties.setQuotaEnabled(false);
        service.checkCanAdd("kb-a", 100, 100, 1000L, "alice", null);
        verify(quotaRepository, never()).findById(anyString());
        verify(metrics, never()).collect(anyString());
    }

    @Test
    void allowQueueWhenExceededOnlyWarns() {
        properties.setAllowQueueWhenExceeded(true);
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(1, 0, 0)));
        when(metrics.collect("kb-a")).thenReturn(usage(1, 1, 1L));
        service.checkCanAdd("kb-a", 1, 0, 0L, "alice", null);
        verify(audit).publish(eq(SpaceAuditEvent.QUOTA_EXCEEDED), eq("alice"), any(), eq("kb-a"),
                any(), eq("quota"), anyString());
    }

    @Test
    void viewExposesUsageAndExceededFlags() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.of(quota(2, 100, 1000L)));
        when(metrics.collect("kb-a")).thenReturn(usage(3, 10, 2000L));
        Map<String, Object> view = service.view("kb-a");
        assertEquals(2L, view.get("maxDocuments"));
        assertEquals(3L, view.get("documents"));
        assertTrue((Boolean) view.get("documentsExceeded"));
        assertFalse((Boolean) view.get("chunksExceeded"));
        assertTrue((Boolean) view.get("storageExceeded"));
        assertEquals("minio", view.get("storageSource"));
    }

    @Test
    void updateCreatesRowAndAudits() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.empty());
        when(quotaRepository.save(any(KbSpaceQuotaEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        KbSpaceQuotaEntity updated = service.update("kb-a", 7, null, 2048L, "alice", "t-2");
        assertEquals(7, updated.getMaxDocuments());
        assertEquals(100000, updated.getMaxChunks());
        assertEquals(2048L, updated.getMaxStorageBytes());
        assertEquals("alice", updated.getUpdatedBy());
        verify(audit).publish(eq(SpaceAuditEvent.QUOTA_UPDATED), eq("alice"), eq("t-2"), eq("kb-a"),
                any(), eq("quota"), anyString());
    }

    @Test
    void updateClampsNegativeToUnlimited() {
        when(quotaRepository.findById("kb-a")).thenReturn(Optional.empty());
        when(quotaRepository.save(any(KbSpaceQuotaEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        KbSpaceQuotaEntity updated = service.update("kb-a", -3, -4, -5L, "alice", null);
        assertEquals(0, updated.getMaxDocuments());
        assertEquals(0, updated.getMaxChunks());
        assertEquals(0L, updated.getMaxStorageBytes());
    }
}
