package com.rag.kb.feedback;

import com.rag.kb.feedback.audit.FeedbackAuditSink;
import com.rag.kb.feedback.config.FeedbackProperties;
import com.rag.kb.feedback.model.UserFeedback;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

/**
 * ============================================================================
 * 反馈异步派发器 FeedbackQueueDispatcher（P24，交付物 1 / 门禁①⑥）
 * ----------------------------------------------------------------------------
 * 问答接口提交反馈时只做 offer，**绝不阻塞会话**：
 *   - 队列满：dropped++ + WARN，调用方仍收到 200（反馈丢失但不影响问答）；
 *   - 落库异常：按 max-retries 指数无关的固定 backoff 重试，每次 retry++；
 *   - 重试耗尽：failed++ + 审计 FEEDBACK_RETRY_FAILED（后台留痕，前端无感）。
 *
 * 队列上限从 FeedbackProperties 实时读取（Nacos 调 queue-size 免重启），
 * 后备 ArrayBlockingQueue 按 MAX_QUEUE_CAPACITY 分配；单 daemon 线程消费。
 * ============================================================================
 */
@Slf4j
public class FeedbackQueueDispatcher implements AutoCloseable {

    /** 回流写动作（可测试替换）。 */
    @FunctionalInterface
    public interface FeedbackWriter {

        /**
         * 写入一条回流样本。
         *
         * @param feedback 反馈快照
         * @return 样本 ID（0=未回流，例如开关在排队期间被关闭）
         * @throws Exception 写库异常（由派发器重试）
         */
        long write(UserFeedback feedback) throws Exception;
    }

    /** 后备队列容量上限。 */
    public static final int MAX_QUEUE_CAPACITY = 100_000;

    private final ThreadPoolExecutor executor;

    private final FeedbackWriter writer;

    private final FeedbackMetrics metrics;

    private final ObjectProvider<FeedbackAuditSink> auditProvider;

    private final ObjectProvider<FeedbackProperties> propertiesProvider;

    private final FeedbackProperties fixedProperties;

    private final IntSupplier liveLimit;

    private final int fallbackCapacity;

    private final AtomicLong submitted = new AtomicLong();

    private final AtomicLong reflowed = new AtomicLong();

    private final AtomicLong dropped = new AtomicLong();

    private final AtomicLong failed = new AtomicLong();

    private final AtomicLong retried = new AtomicLong();

    /**
     * Spring 构造（热生效）。
     *
     * @param propertiesProvider 配置
     * @param writer             写端
     * @param metrics            指标
     * @param auditProvider      审计
     */
    public FeedbackQueueDispatcher(ObjectProvider<FeedbackProperties> propertiesProvider,
                                   FeedbackWriter writer, FeedbackMetrics metrics,
                                   ObjectProvider<FeedbackAuditSink> auditProvider) {
        this(propertiesProvider, null, writer, metrics, auditProvider,
                () -> propertiesProvider == null ? 256
                        : propertiesProvider.getIfAvailable(FeedbackProperties::new).effectiveQueueSize());
    }

    /**
     * 固定配置构造（单测用）。
     *
     * @param properties 配置
     * @param writer     写端
     * @param metrics    指标
     * @param audit      审计（可 null）
     */
    public FeedbackQueueDispatcher(FeedbackProperties properties, FeedbackWriter writer,
                                   FeedbackMetrics metrics, FeedbackAuditSink audit) {
        this(null, properties, writer, metrics, null,
                () -> properties == null ? 256 : properties.effectiveQueueSize());
        this.fixedAudit = audit;
    }

    private FeedbackQueueDispatcher(ObjectProvider<FeedbackProperties> propertiesProvider,
                                    FeedbackProperties fixedProperties, FeedbackWriter writer,
                                    FeedbackMetrics metrics, ObjectProvider<FeedbackAuditSink> auditProvider,
                                    IntSupplier liveLimit) {
        this.propertiesProvider = propertiesProvider;
        this.fixedProperties = fixedProperties;
        this.writer = writer;
        this.metrics = metrics;
        this.auditProvider = auditProvider;
        this.fixedAudit = null;
        this.liveLimit = liveLimit == null ? () -> 256 : liveLimit;
        this.fallbackCapacity = Math.max(1, Math.min(
                fixedProperties == null ? 256 : fixedProperties.effectiveQueueSize(), MAX_QUEUE_CAPACITY));
        AtomicInteger seq = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "retrieval-feedback-writer-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(fallbackCapacity, 1)), factory, (r, pool) -> {
                    throw new RejectedExecutionException("feedback queue full, size=" + pool.getQueue().size());
                });
    }

    private FeedbackAuditSink fixedAudit;

    /**
     * 提交一条反馈（非阻塞）。
     *
     * @param feedback 反馈
     * @return true=已入队；false=队列满/异常（丢弃）
     */
    public boolean submit(UserFeedback feedback) {
        if (feedback == null) {
            return false;
        }
        int limit = queueLimit();
        if (executor.getQueue().size() >= limit) {
            return reject(feedback, "queue limit reached (" + limit + ")");
        }
        try {
            submitted.incrementAndGet();
            executor.execute(() -> runWithRetry(feedback));
            return true;
        } catch (RejectedExecutionException e) {
            return reject(feedback, e.getMessage());
        } catch (Exception e) {
            log.warn("[Feedback] 反馈入队异常（忽略，不影响问答） err={}", e.getMessage());
            return false;
        }
    }

    private void runWithRetry(UserFeedback feedback) {
        FeedbackProperties props = props();
        int maxRetries = props.effectiveMaxRetries();
        long backoff = props.effectiveRetryBackoffMs();
        Exception last = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                long sampleId = writer.write(feedback);
                if (sampleId > 0) {
                    reflowed.incrementAndGet();
                    log.info("[Feedback] 回流完成 kb={} type={} sampleId={} operator={} attempt={}",
                            feedback.kbId(), feedback.type(), sampleId, feedback.submittedBy(), attempt + 1);
                } else {
                    log.info("[Feedback] 回流被跳过（开关关闭或达日上限） kb={} type={} operator={}",
                            feedback.kbId(), feedback.type(), feedback.submittedBy());
                }
                return;
            } catch (Exception e) {
                last = e;
                if (attempt < maxRetries) {
                    retried.incrementAndGet();
                    if (metrics != null) {
                        metrics.onRetry();
                    }
                    log.warn("[Feedback] 回流失败，{}ms 后重试（{}/{}） kb={} err={}",
                            backoff, attempt + 1, maxRetries, feedback.kbId(), e.getMessage());
                    sleep(backoff);
                }
            }
        }
        failed.incrementAndGet();
        String message = last == null ? "unknown" : last.getMessage();
        log.warn("[Feedback] 回流重试耗尽（已丢弃，不影响问答） kb={} type={} err={}",
                feedback.kbId(), feedback.type(), message);
        audit().onEvent("FEEDBACK_RETRY_FAILED", feedback.submittedBy(), feedback.kbId(),
                feedback.sessionId(), feedback.messageId(), feedback.traceId(),
                "retries=" + maxRetries + ",err=" + message);
    }

    private boolean reject(UserFeedback feedback, String reason) {
        long total = dropped.incrementAndGet();
        log.warn("[Feedback] 反馈队列已满，丢弃（不阻塞问答） dropped={} kb={} reason={}",
                total, feedback.kbId(), reason);
        return false;
    }

    /** 当前生效队列上限。 */
    public int queueLimit() {
        try {
            int limit = liveLimit.getAsInt();
            return limit > 0 ? Math.min(limit, MAX_QUEUE_CAPACITY) : fallbackCapacity;
        } catch (Exception e) {
            return fallbackCapacity;
        }
    }

    private FeedbackProperties props() {
        if (fixedProperties != null) {
            return fixedProperties;
        }
        return propertiesProvider == null ? new FeedbackProperties()
                : propertiesProvider.getIfAvailable(FeedbackProperties::new);
    }

    private FeedbackAuditSink audit() {
        if (fixedAudit != null) {
            return fixedAudit;
        }
        FeedbackAuditSink sink = auditProvider == null ? null : auditProvider.getIfAvailable();
        return sink == null ? (event, operator, kbId, sessionId, messageId, traceId, detail) -> {
        } : sink;
    }

    private void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 已提交数。 */
    public long submitted() {
        return submitted.get();
    }

    /** 成功回流数。 */
    public long reflowed() {
        return reflowed.get();
    }

    /** 队列满丢弃数。 */
    public long dropped() {
        return dropped.get();
    }

    /** 重试耗尽失败数。 */
    public long failed() {
        return failed.get();
    }

    /** 重试次数。 */
    public long retried() {
        return retried.get();
    }

    /** 队列积压深度。 */
    public int depth() {
        return executor.getQueue().size();
    }

    /** 等待队列清空（测试/收尾）。 */
    public boolean awaitIdle(long timeoutMillis) {
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMillis);
        while (System.currentTimeMillis() < deadline) {
            if (executor.getQueue().isEmpty() && executor.getActiveCount() == 0) {
                return true;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return executor.getQueue().isEmpty() && executor.getActiveCount() == 0;
    }

    @Override
    public void close() {
        executor.shutdown();
    }
}
