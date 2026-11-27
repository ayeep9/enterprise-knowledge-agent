package com.rag.gateway.slo;

import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * ============================================================================
 * 优先级线程池 PriorityThreadPoolExecutor（P31 门禁②④）
 * ----------------------------------------------------------------------------
 * 正常池与慢查询池各持一个实例，线程名前缀区分（slo-normal-* / slo-slow-*），
 * 便于日志、线程栈与门禁证据直接观察「请求跑在哪个池」。
 *
 * 设计取舍：
 *   - 队列使用 PriorityBlockingQueue，任务按 priority 升序（0 最高）出队；
 *     并发度用 corePoolSize 表达（动态调整即热扩容），allowCoreThreadTimeOut
 *     让空闲线程回收，避免长期占用。
 *   - 队列长度由 maxQueue 软限制（PriorityBlockingQueue 本身无界），
 *     入队前检查，满则抛 RejectedExecutionException，由上层做优先级降级决策。
 * ============================================================================
 */
public class PriorityThreadPoolExecutor {

    /** 池名（normal / slow）。 */
    private final String name;

    /** 底层执行器。 */
    private final ThreadPoolExecutor executor;

    /** 排队上限。 */
    private volatile int maxQueue;

    /** 已完成任务数。 */
    private final LongAdder completed = new LongAdder();

    /** 拒绝次数。 */
    private final LongAdder rejected = new LongAdder();

    /** 全局序号（同优先级 FIFO）。 */
    private final AtomicInteger sequence = new AtomicInteger();

    /**
     * 构造。
     *
     * @param name             池名
     * @param concurrency      并发度（core=max）
     * @param maxQueue         排队上限
     * @param keepAliveSeconds 空闲回收秒数
     */
    public PriorityThreadPoolExecutor(String name, int concurrency, int maxQueue, int keepAliveSeconds) {
        this.name = name;
        this.maxQueue = Math.max(1, maxQueue);
        int c = Math.max(1, concurrency);
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger idx = new AtomicInteger();

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "slo-" + name + "-" + idx.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
        this.executor = new ThreadPoolExecutor(c, c, Math.max(1, keepAliveSeconds), TimeUnit.SECONDS,
                new PriorityBlockingQueue<>(), factory, new ThreadPoolExecutor.AbortPolicy());
        this.executor.allowCoreThreadTimeOut(true);
    }

    /**
     * 提交任务。
     *
     * @param task     任务
     * @param priority 优先级（0 最高）
     */
    public void execute(Runnable task, int priority) {
        if (executor.getQueue().size() >= maxQueue) {
            rejected.increment();
            throw new RejectedExecutionException("slo-" + name + " queue full");
        }
        executor.execute(new PrioritizedTask(priority, sequence.incrementAndGet(), task, this));
    }

    /** 池名。 */
    public String name() {
        return name;
    }

    /** 当前活跃线程数。 */
    public int activeCount() {
        return executor.getActiveCount();
    }

    /** 当前排队数。 */
    public int queueSize() {
        return executor.getQueue().size();
    }

    /** 当前线程数。 */
    public int poolSize() {
        return executor.getPoolSize();
    }

    /** 已完成任务数。 */
    public long completedCount() {
        return completed.sum();
    }

    /** 拒绝次数。 */
    public long rejectedCount() {
        return rejected.sum();
    }

    /** 并发度。 */
    public int concurrency() {
        return executor.getCorePoolSize();
    }

    /** 排队上限。 */
    public int queueCapacity() {
        return maxQueue;
    }

    /** 动态调整并发度（热扩容/缩容）。 */
    public void setConcurrency(int value) {
        int c = Math.max(1, value);
        // ThreadPoolExecutor 要求 core <= max：扩容先抬 max，缩容先降 core，否则抛 IllegalArgumentException
        if (c > executor.getMaximumPoolSize()) {
            executor.setMaximumPoolSize(c);
            executor.setCorePoolSize(c);
        } else {
            executor.setCorePoolSize(c);
            executor.setMaximumPoolSize(c);
        }
    }

    /** 动态调整排队上限。 */
    public void setQueueCapacity(int value) {
        this.maxQueue = Math.max(1, value);
    }

    /** 关闭。 */
    public void shutdown() {
        executor.shutdownNow();
    }

    /** 带优先级的任务包装。 */
    private static final class PrioritizedTask implements Runnable, Comparable<PrioritizedTask> {
        private final int priority;
        private final long seq;
        private final Runnable delegate;
        private final PriorityThreadPoolExecutor owner;

        PrioritizedTask(int priority, long seq, Runnable delegate, PriorityThreadPoolExecutor owner) {
            this.priority = priority;
            this.seq = seq;
            this.delegate = delegate;
            this.owner = owner;
        }

        @Override
        public void run() {
            try {
                delegate.run();
            } finally {
                owner.completed.increment();
            }
        }

        @Override
        public int compareTo(PrioritizedTask other) {
            int byPriority = Integer.compare(this.priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(this.seq, other.seq);
        }
    }
}
