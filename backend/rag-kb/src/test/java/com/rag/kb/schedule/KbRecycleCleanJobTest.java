package com.rag.kb.schedule;

import com.rag.common.lock.LockService;
import com.rag.kb.config.RecycleProperties;
import com.rag.kb.recycle.KbDocRecycleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P18 回收站定时清理任务单测（门禁④）：开关跳过、分布式锁互斥、TTL + 重试计数、异常不打穿调度。
 */
class KbRecycleCleanJobTest {

    private KbDocRecycleService recycleService;
    private RecycleProperties properties;
    private LockService lockService;
    private KbRecycleCleanJob job;

    @BeforeEach
    void setUp() {
        recycleService = mock(KbDocRecycleService.class);
        properties = new RecycleProperties();
        lockService = mock(LockService.class);
        job = new KbRecycleCleanJob(recycleService, properties, lockService);
    }

    @SuppressWarnings("unchecked")
    private void lockAcquired() {
        when(lockService.callWithLock(anyString(), any(Duration.class), any(Supplier.class), any(Supplier.class)))
                .thenAnswer(inv -> ((Supplier<Integer>) inv.getArgument(2)).get());
    }

    @SuppressWarnings("unchecked")
    private void lockBusy() {
        when(lockService.callWithLock(anyString(), any(Duration.class), any(Supplier.class), any(Supplier.class)))
                .thenAnswer(inv -> ((Supplier<Integer>) inv.getArgument(3)).get());
    }

    @Test
    @DisplayName("总开关关闭 → 不取锁、不清理")
    void skipsWhenDisabled() {
        properties.setEnabled(false);

        assertEquals(0, job.runOnce());
        verifyNoInteractions(lockService);
        verify(recycleService, never()).purgeExpiredBatch();
    }

    @Test
    @DisplayName("定时清理开关关闭 → 不取锁、不清理")
    void skipsWhenCleanDisabled() {
        properties.setCleanEnabled(false);

        assertEquals(0, job.runOnce());
        verifyNoInteractions(lockService);
    }

    @Test
    @DisplayName("拿到分布式锁 → 执行一批 = TTL 硬删 + 索引重试")
    void runsBatchWhenLockAcquired() {
        lockAcquired();
        when(recycleService.purgeExpiredBatch()).thenReturn(2);
        when(recycleService.retryCleanBatch()).thenReturn(1);

        assertEquals(3, job.runOnce());
        verify(recycleService).purgeExpiredBatch();
        verify(recycleService).retryCleanBatch();
    }

    @Test
    @DisplayName("锁被其他实例持有 → 本轮跳过（返回 0）")
    void skipsWhenLockBusy() {
        lockBusy();

        assertEquals(0, job.runOnce());
        verify(recycleService, never()).purgeExpiredBatch();
    }

    @Test
    @DisplayName("调度入口异常不打穿调度线程")
    void scheduledSwallowsExceptions() {
        when(lockService.callWithLock(anyString(), any(Duration.class), any(Supplier.class), any(Supplier.class)))
                .thenThrow(new IllegalStateException("redis down"));

        assertDoesNotThrow(() -> job.scheduled());
    }
}
