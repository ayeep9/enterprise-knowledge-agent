package com.rag.kb.feedback;

import com.rag.kb.feedback.audit.FeedbackAuditSink;
import com.rag.kb.feedback.config.FeedbackProperties;
import com.rag.kb.feedback.model.FeedbackTypeEnum;
import com.rag.kb.feedback.model.UserFeedback;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 异步派发：重试、丢弃、队列上限（P24 门禁①⑥）。
 */
class FeedbackQueueDispatcherTest {

    private UserFeedback feedback() {
        return new UserFeedback(1L, "m1", "kb-a", "q", FeedbackTypeEnum.HALLUCINATION, null,
                "t1", "exp1", "variant-A", "sig", "esig", "MISS", 10, List.of(), "alice", null);
    }

    @Test
    void writeSuccess_countsReflowed() {
        FeedbackProperties props = new FeedbackProperties();
        FeedbackMetrics metrics = org.mockito.Mockito.mock(FeedbackMetrics.class);
        FeedbackQueueDispatcher d = new FeedbackQueueDispatcher(props, f -> 42L, metrics, null);
        assertTrue(d.submit(feedback()));
        assertTrue(d.awaitIdle(2000));
        assertEquals(1, d.reflowed());
        assertEquals(1, d.submitted());
        d.close();
    }

    @Test
    void retryThenSuccess_countsRetriedAndReflowed() {
        FeedbackProperties props = new FeedbackProperties();
        props.setMaxRetries(2);
        props.setRetryBackoffMs(1);
        AtomicInteger attempts = new AtomicInteger();
        FeedbackQueueDispatcher d = new FeedbackQueueDispatcher(props, f -> {
            if (attempts.incrementAndGet() < 3) {
                throw new IllegalStateException("db down");
            }
            return 7L;
        }, null, null);
        assertTrue(d.submit(feedback()));
        assertTrue(d.awaitIdle(3000));
        assertEquals(2, d.retried());
        assertEquals(1, d.reflowed());
        d.close();
    }

    @Test
    void retryExhausted_countsFailedAndAudits() {
        FeedbackProperties props = new FeedbackProperties();
        props.setMaxRetries(1);
        props.setRetryBackoffMs(1);
        List<String> events = new CopyOnWriteArrayList<>();
        FeedbackAuditSink sink = (event, operator, kbId, sessionId, messageId, traceId, detail) ->
                events.add(event);
        FeedbackQueueDispatcher d = new FeedbackQueueDispatcher(props, f -> {
            throw new IllegalStateException("boom");
        }, null, sink);
        assertTrue(d.submit(feedback()));
        assertTrue(d.awaitIdle(3000));
        assertEquals(1, d.failed());
        assertTrue(events.contains("FEEDBACK_RETRY_FAILED"));
        d.close();
    }

    @Test
    void writerReturnsZero_notCountedAsReflowed() {
        FeedbackProperties props = new FeedbackProperties();
        FeedbackQueueDispatcher d = new FeedbackQueueDispatcher(props, f -> 0L, null, null);
        assertTrue(d.submit(feedback()));
        assertTrue(d.awaitIdle(2000));
        assertEquals(0, d.reflowed());
        d.close();
    }

    @Test
    void queueFull_dropsWithoutThrowing() {
        FeedbackProperties props = new FeedbackProperties();
        props.setQueueSize(1);
        FeedbackQueueDispatcher d = new FeedbackQueueDispatcher(props, f -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 1L;
        }, null, null);
        assertTrue(d.submit(feedback()));
        boolean sawDrop = false;
        for (int i = 0; i < 20 && !sawDrop; i++) {
            sawDrop = !d.submit(feedback());
        }
        assertTrue(sawDrop, "队列满时应丢弃并返回 false");
        assertTrue(d.dropped() >= 1);
        d.close();
    }

    @Test
    void nullFeedback_ignored() {
        FeedbackProperties props = new FeedbackProperties();
        FeedbackQueueDispatcher d = new FeedbackQueueDispatcher(props, f -> 1L, null, null);
        assertFalse(d.submit(null));
        d.close();
    }
}
