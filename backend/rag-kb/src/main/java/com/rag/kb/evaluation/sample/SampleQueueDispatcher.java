package com.rag.kb.evaluation.sample;

import com.rag.kb.metric.EvaluationMetrics;
import lombok.extern.slf4j.Slf4j;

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
 * 采样异步派发器 SampleQueueDispatcher（P23 交付物 1 / 门禁①⑥）
 * ----------------------------------------------------------------------------
 * 主链路只做 offer：单线程 + 有界队列（容量 queue-size）。
 *   - 队列满：拒绝策略里 dropped++ 并 WARN，调用方立即返回，**绝不阻塞检索**；
 *   - 写库异常：SampleWriter 自行吞掉并计数，不冒泡到消费线程；
 *   - 队列延迟：任务执行时用入队时间戳计算 kb.retrieval.evaluation.queue.delay。
 *
 * 线程为 daemon，命名 retrieval-eval-writer，随容器关闭销毁（destroy()）。
 * ============================================================================
 */
@Slf4j
public class SampleQueueDispatcher implements AutoCloseable {

    /** 样本落库动作（可测试替换）。 */
    @FunctionalInterface
    public interface SampleWriter {

        /**
         * 写入一条样本（实现方必须自行吞异常）。
         *
         * @param payload 采样载荷
         */
        void write(RetrievalSamplePayload payload);
    }

    private final ThreadPoolExecutor executor;

    private final SampleWriter writer;

    private final EvaluationMetrics metrics;

    private final AtomicLong submitted = new AtomicLong();

    private final AtomicLong dropped = new AtomicLong();

    private final AtomicLong written = new AtomicLong();

    private final AtomicLong failed = new AtomicLong();

    /**
     * 构造。
     *
     * @param queueSize 队列容量（>=1）
     * @param writer    落库动作
     * @param metrics   指标（可 null）
     */
    public SampleQueueDispatcher(int queueSize, SampleWriter writer, EvaluationMetrics metrics) {
        this(queueSize, writer, metrics, null);
    }

    /**
     * 热生效构造：后备队列按 MAX_QUEUE_CAPACITY 分配，实际积压上限每次提交时从 liveLimit 读取，
     * 因此 Nacos 调整 queue-size 后无需重启（调小立即生效，调大不超过后备容量）。
     *
     * @param writer     落库动作
     * @param metrics    指标（可 null）
     * @param liveLimit  实时上限（返回 <=0 表示不限，按后备容量）
     */
    public SampleQueueDispatcher(SampleWriter writer, EvaluationMetrics metrics, IntSupplier liveLimit) {
        this(MAX_QUEUE_CAPACITY, writer, metrics, liveLimit);
    }

    private SampleQueueDispatcher(int queueSize, SampleWriter writer, EvaluationMetrics metrics, IntSupplier liveLimit) {
        this.writer = writer;
        this.metrics = metrics;
        int capacity = Math.max(1, Math.min(queueSize, MAX_QUEUE_CAPACITY));
        this.liveLimit = liveLimit == null ? () -> capacity : liveLimit;
        this.fallbackCapacity = capacity;
        AtomicInteger seq = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "retrieval-eval-writer-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), factory, (r, pool) -> {
                    // 只抛拒绝异常，由 submit 统一计数，避免 dropped 双计
                    throw new RejectedExecutionException("sampling queue full, size=" + pool.getQueue().size());
                });
    }

    /** 后备队列容量上限（与 EvaluationProperties#effectiveQueueSize 的 clamp 上限一致）。 */
    public static final int MAX_QUEUE_CAPACITY = 100000;

    private final IntSupplier liveLimit;

    private final int fallbackCapacity;

    /** 当前生效的队列上限（liveLimit 异常时回落后备容量）。 */
    public int queueLimit() {
        try {
            int limit = liveLimit.getAsInt();
            return limit > 0 ? Math.min(limit, MAX_QUEUE_CAPACITY) : fallbackCapacity;
        } catch (Exception e) {
            return fallbackCapacity;
        }
    }

    /**
     * 提交样本。
     *
     * @param payload 采样载荷
     * @return true=已入队；false=被拒绝（队列满）
     */
    public boolean submit(RetrievalSamplePayload payload) {
        if (payload == null) {
            return false;
        }
        int limit = queueLimit();
        if (executor.getQueue().size() >= limit) {
            return reject(payload, "queue limit reached (" + limit + ")");
        }
        try {
            long enqueuedAt = System.currentTimeMillis();
            submitted.incrementAndGet();
            executor.execute(() -> {
                long delay = Math.max(0, System.currentTimeMillis() - enqueuedAt);
                if (metrics != null) {
                    metrics.onQueueDelay(delay);
                }
                try {
                    writer.write(payload);
                    written.incrementAndGet();
                } catch (Exception e) {
                    failed.incrementAndGet();
                    if (metrics != null) {
                        metrics.onWriteFailed();
                    }
                    log.warn("[Evaluation] 样本落库失败（已丢弃，不影响检索） kb={} err={}",
                            payload.kbId(), e.getMessage());
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            return reject(payload, e.getMessage());
        } catch (Exception e) {
            log.warn("[Evaluation] 采样提交异常（忽略） err={}", e.getMessage());
            return false;
        }
    }

    /** 丢弃一条样本（计数 + 指标 + 告警），返回 false 供调用方直接使用。 */
    private boolean reject(RetrievalSamplePayload payload, String reason) {
        long total = dropped.incrementAndGet();
        if (metrics != null) {
            metrics.onQueueDropped();
        }
        log.warn("[Evaluation] 采样队列已满，丢弃样本（不阻塞检索） dropped={} kb={} reason={}",
                total, payload.kbId(), reason);
        return false;
    }

    /** 已提交数。 */
    public long submitted() {
        return submitted.get();
    }

    /** 丢弃数（队列满/拒绝）。 */
    public long dropped() {
        return dropped.get();
    }

    /** 成功落库数。 */
    public long written() {
        return written.get();
    }

    /** 落库失败数。 */
    public long failed() {
        return failed.get();
    }

    /** 队列积压深度。 */
    public int depth() {
        return executor.getQueue().size();
    }

    /** 等待队列中的任务执行完（测试/收尾用）。 */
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
