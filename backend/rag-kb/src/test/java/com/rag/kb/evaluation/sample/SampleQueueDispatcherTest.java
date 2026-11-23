package com.rag.kb.evaluation.sample;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 采样队列单测（P23 门禁①⑥：队列满丢弃不阻塞、写库异常只丢样本）。
 */
class SampleQueueDispatcherTest {

    private static RetrievalSamplePayload payload(String kb) {
        return new RetrievalSamplePayload(kb, "baseline", "baseline", "q", null, null,
                "MISS", "t", 1, 1, "{}", "[]", System.currentTimeMillis());
    }

    @Test
    void writerSuccessIsCounted() {
        AtomicInteger writes = new AtomicInteger();
        SampleQueueDispatcher dispatcher = new SampleQueueDispatcher(8, p -> writes.incrementAndGet(), null);
        try {
            assertTrue(dispatcher.submit(payload("kb-a")));
            assertTrue(dispatcher.awaitIdle(3_000));
            assertEquals(1, writes.get());
            assertEquals(1, dispatcher.submitted());
            assertEquals(1, dispatcher.written());
            assertEquals(0, dispatcher.failed());
            assertEquals(0, dispatcher.dropped());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void writerFailureIsSwallowedAndCounted() {
        SampleQueueDispatcher dispatcher = new SampleQueueDispatcher(8, p -> {
            throw new IllegalStateException("db down");
        }, null);
        try {
            assertTrue(dispatcher.submit(payload("kb-a")));
            assertTrue(dispatcher.awaitIdle(3_000));
            assertEquals(1, dispatcher.failed());
            assertEquals(0, dispatcher.written());
            assertEquals(0, dispatcher.dropped());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void fullQueueDropsInsteadOfBlocking() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SampleQueueDispatcher dispatcher = new SampleQueueDispatcher(1, p -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, null);
        try {
            assertTrue(dispatcher.submit(payload("kb-a")));
            assertTrue(started.await(3, TimeUnit.SECONDS), "写线程应已取走第一个样本");
            assertTrue(dispatcher.submit(payload("kb-b")), "队列容量 1，第二个可入队");
            long begin = System.currentTimeMillis();
            assertFalse(dispatcher.submit(payload("kb-c")), "队列已满，第三个应被拒绝");
            long cost = System.currentTimeMillis() - begin;
            assertTrue(cost < 1_000, "拒绝应立返回，实际 " + cost + "ms");
            assertEquals(1, dispatcher.dropped());
        } finally {
            release.countDown();
            dispatcher.close();
        }
    }

    @Test
    void queueLimitIsHotWithoutRestart() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger limit = new AtomicInteger(2);
        SampleQueueDispatcher dispatcher = new SampleQueueDispatcher(p -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, null, limit::get);
        try {
            assertTrue(dispatcher.submit(payload("kb-a")));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertEquals(2, dispatcher.queueLimit());
            assertTrue(dispatcher.submit(payload("kb-b")));
            assertTrue(dispatcher.submit(payload("kb-c")));
            assertFalse(dispatcher.submit(payload("kb-d")), "积压达到实时上限 2 应拒绝");
            assertEquals(1, dispatcher.dropped());
            limit.set(10);
            assertEquals(10, dispatcher.queueLimit());
            assertTrue(dispatcher.submit(payload("kb-e")), "上限热调大后立即可入队");
        } finally {
            release.countDown();
            dispatcher.close();
        }
    }

    @Test
    void nullPayloadIsRejected() {
        SampleQueueDispatcher dispatcher = new SampleQueueDispatcher(4, p -> { }, null);
        try {
            assertFalse(dispatcher.submit(null));
            assertEquals(0, dispatcher.submitted());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void depthReflectsBacklog() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        SampleQueueDispatcher dispatcher = new SampleQueueDispatcher(4, p -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, null);
        try {
            dispatcher.submit(payload("kb-a"));
            dispatcher.submit(payload("kb-b"));
            Thread.sleep(100L);
            assertTrue(dispatcher.depth() >= 1);
        } finally {
            release.countDown();
            dispatcher.close();
        }
    }
}
