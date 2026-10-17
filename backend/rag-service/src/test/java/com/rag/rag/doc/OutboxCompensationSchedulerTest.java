package com.rag.rag.doc;

import com.rag.rag.config.OutboxRescanProperties;
import com.rag.common.entity.OutboxEntity;
import com.rag.common.lock.LockService;
import com.rag.common.repository.OutboxRepository;
import com.rag.common.obs.BadCaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A2：OutboxCompensationScheduler 单元测试（全 mock，不依赖真实 DB/外部资源）。
 * 覆盖：
 *   - FAILED → 补偿成功 → SUCCEEDED（attempts 递增）；
 *   - 补偿失败 attempts++，未达上限保持 FAILED；
 *   - attempts 达上限 → NEEDS_MANUAL + bad case 登记（[ALERT][NEEDS_MANUAL]）；
 *   - 退避未到 → 本轮跳过（不调用 compensate）；
 *   - 指数退避毫秒计算（backoffMs = base * 2^attempts）。
 */
class OutboxCompensationSchedulerTest {

    private OutboxRepository outboxRepo;
    private DocService docService;
    private BadCaseService badCase;
    private OutboxRescanProperties props;
    private OutboxCompensationScheduler scheduler;

    @BeforeEach
    void setUp() {
        outboxRepo = mock(OutboxRepository.class);
        docService = mock(DocService.class);
        badCase = mock(BadCaseService.class);
        props = new OutboxRescanProperties();
        // 测试用小退避基数，避免时间敏感
        props.setBackoffBaseMs(1000);
        props.setMaxAttempts(3);
        props.setEnabled(true);
        // 测试桩：锁总是拿到（直接执行动作），不影响单实例原行为断言
        LockService lockAlwaysRun = new LockService() {
            public String tryLock(String key, Duration ttl) { return "test-owner"; }
            public void unlock(String key, String owner) { }
            public boolean runWithLock(String key, Duration ttl, Runnable action) { action.run(); return true; }
            @SuppressWarnings("unchecked")
            public <T> T callWithLock(String key, Duration ttl, Supplier<T> action, Supplier<T> onLockFail) { return action.get(); }
        };
        scheduler = new OutboxCompensationScheduler(outboxRepo, docService, badCase, props, lockAlwaysRun);
    }

    /** 造一条 FAILED outbox，updatedAt 很久以前（退避已过）。 */
    private OutboxEntity failedBox(long id, long docId, String op, int attempts) {
        OutboxEntity o = new OutboxEntity();
        o.setId(id);
        o.setDocId(docId);
        o.setOperation(op);
        o.setState(OutboxEntity.STATE_FAILED);
        o.setAttempts(attempts);
        o.setErrorMsg("prev err");
        o.setCreatedAt(LocalDateTime.now().minusHours(1));
        o.setUpdatedAt(LocalDateTime.now().minusHours(1)); // 退避已过
        return o;
    }

    /**
     * 成功路径：FAILED outbox 经补偿成功 → state=SUCCEEDED、errorMsg 清空、attempts+1。
     */
    @Test
    void rescan_success_movesFailedToSucceeded() throws Exception {
        OutboxEntity o = failedBox(1L, 100L, OutboxEntity.OP_SOFT_DELETE, 0);
        when(outboxRepo.findByStateOrderByCreatedAtAsc(OutboxEntity.STATE_FAILED))
                .thenReturn(List.of(o));

        scheduler.rescan();

        verify(docService).compensate(o);
        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo).save(cap.capture());
        OutboxEntity saved = cap.getValue();
        assertEquals(OutboxEntity.STATE_SUCCEEDED, saved.getState());
        assertEquals(1, saved.getAttempts());
        assertNull(saved.getErrorMsg());
    }

    /**
     * 补偿失败且未达上限：保持 FAILED，attempts++，不登记人工。
     */
    @Test
    void rescan_compensateFails_belowMax_keepsFailed() throws Exception {
        OutboxEntity o = failedBox(2L, 101L, OutboxEntity.OP_RESTORE, 0);
        doThrow(new RuntimeException("still down")).when(docService).compensate(o);
        when(outboxRepo.findByStateOrderByCreatedAtAsc(OutboxEntity.STATE_FAILED))
                .thenReturn(List.of(o));

        scheduler.rescan();

        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo).save(cap.capture());
        OutboxEntity saved = cap.getValue();
        assertEquals(OutboxEntity.STATE_FAILED, saved.getState());
        assertEquals(1, saved.getAttempts());
        assertTrue(saved.getErrorMsg().contains("still down"));
        verify(badCase, never()).recordToolError(any(), any());
    }

    /**
     * 补偿失败且本次 attempts+1 达到上限 → 直接转 NEEDS_MANUAL + bad case 登记。
     */
    @Test
    void rescan_reachesMax_escalatesToManual() throws Exception {
        // 当前 attempts=2，本次失败后 next=3=max → 转人工
        OutboxEntity o = failedBox(3L, 102L, OutboxEntity.OP_PURGE, 2);
        doThrow(new RuntimeException("persistent")).when(docService).compensate(o);
        when(outboxRepo.findByStateOrderByCreatedAtAsc(OutboxEntity.STATE_FAILED))
                .thenReturn(List.of(o));

        scheduler.rescan();

        ArgumentCaptor<OutboxEntity> cap = ArgumentCaptor.forClass(OutboxEntity.class);
        verify(outboxRepo).save(cap.capture());
        OutboxEntity saved = cap.getValue();
        assertEquals(OutboxEntity.STATE_NEEDS_MANUAL, saved.getState());
        assertEquals(3, saved.getAttempts());
        assertTrue(saved.getErrorMsg().contains("NEEDS_MANUAL"));
        verify(badCase).recordToolError(any(), contains("NEEDS_MANUAL"));
    }

    /**
     * 已达上限（attempts>=max）但仍被扫到（理论上不会，双保险）→ 直接转人工，不再次补偿。
     */
    @Test
    void rescan_alreadyAtMax_escalatesWithoutCompensate() throws Exception {
        OutboxEntity o = failedBox(4L, 103L, OutboxEntity.OP_SOFT_DELETE, 3);
        when(outboxRepo.findByStateOrderByCreatedAtAsc(OutboxEntity.STATE_FAILED))
                .thenReturn(List.of(o));

        scheduler.rescan();

        verify(docService, never()).compensate(any());
        verify(badCase).recordToolError(any(), contains("NEEDS_MANUAL"));
    }

    /**
     * 退避未到：updatedAt 距现在不足 backoff → 本轮跳过，不调 compensate。
     */
    @Test
    void rescan_backoffNotElapsed_skips() throws Exception {
        OutboxEntity o = failedBox(5L, 104L, OutboxEntity.OP_SOFT_DELETE, 0);
        o.setUpdatedAt(LocalDateTime.now()); // 刚更新，退避 1000ms 未过
        when(outboxRepo.findByStateOrderByCreatedAtAsc(OutboxEntity.STATE_FAILED))
                .thenReturn(List.of(o));

        scheduler.rescan();

        verify(docService, never()).compensate(any());
        verify(outboxRepo, never()).save(any());
    }

    /**
     * 退避计算：base * 2^attempts。
     */
    @Test
    void backoffMs_isExponential() {
        assertEquals(1000L, scheduler.backoffMs(0));
        assertEquals(2000L, scheduler.backoffMs(1));
        assertEquals(4000L, scheduler.backoffMs(2));
        assertEquals(8000L, scheduler.backoffMs(3));
    }

    /**
     * 关闭开关：rescan 不查库、不补偿。
     */
    @Test
    void rescan_disabled_doesNothing() {
        props.setEnabled(false);
        scheduler.rescan();
        verify(outboxRepo, never()).findByStateOrderByCreatedAtAsc(any());
    }
}
