package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 优先级线程池单测（P31 门禁②④）：优先级出队顺序、队列满拒绝、动态扩缩容、线程名区分。
 */
class PriorityThreadPoolExecutorTest {

    @Test
    @DisplayName("单线程池中按优先级出队：0 最高，同级 FIFO")
    void priorityOrder() throws Exception {
        PriorityThreadPoolExecutor pool = new PriorityThreadPoolExecutor("normal", 1, 10, 60);
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(3);

        pool.execute(() -> {
            started.countDown();
            await(gate);
        }, 9);
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

        pool.execute(() -> {
            order.add("low");
            done.countDown();
        }, 2);
        pool.execute(() -> {
            order.add("high");
            done.countDown();
        }, 0);
        pool.execute(() -> {
            order.add("mid");
            done.countDown();
        }, 1);
        assertThat(pool.queueSize()).isEqualTo(3);

        gate.countDown();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(order).containsExactly("high", "mid", "low");
        assertThat(pool.completedCount()).isEqualTo(4);
        pool.shutdown();
    }

    @Test
    @DisplayName("队列达到上限后拒绝新任务并累计拒绝次数")
    void rejectWhenQueueFull() throws Exception {
        PriorityThreadPoolExecutor pool = new PriorityThreadPoolExecutor("normal", 1, 1, 60);
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        pool.execute(() -> {
            started.countDown();
            await(gate);
        }, 0);
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        pool.execute(() -> { }, 0);

        assertThatThrownBy(() -> pool.execute(() -> { }, 2))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageContaining("queue full");
        assertThat(pool.rejectedCount()).isEqualTo(1);
        gate.countDown();
        pool.shutdown();
    }

    @Test
    @DisplayName("支持运行时调整并发度与队列上限")
    void dynamicResize() {
        PriorityThreadPoolExecutor pool = new PriorityThreadPoolExecutor("slow", 1, 1, 30);
        assertThat(pool.concurrency()).isEqualTo(1);
        assertThat(pool.queueCapacity()).isEqualTo(1);
        pool.setConcurrency(4);
        pool.setQueueCapacity(50);
        assertThat(pool.concurrency()).isEqualTo(4);
        assertThat(pool.queueCapacity()).isEqualTo(50);
        pool.shutdown();
    }

    @Test
    @DisplayName("线程名带池名前缀，便于慢池/正常池取证")
    void threadNaming() throws Exception {
        PriorityThreadPoolExecutor pool = new PriorityThreadPoolExecutor("slow", 1, 4, 30);
        CountDownLatch done = new CountDownLatch(1);
        List<String> names = Collections.synchronizedList(new ArrayList<>());
        pool.execute(() -> {
            names.add(Thread.currentThread().getName());
            done.countDown();
        }, 0);
        assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(names).hasSize(1);
        assertThat(names.get(0)).startsWith("slo-slow-");
        pool.shutdown();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
