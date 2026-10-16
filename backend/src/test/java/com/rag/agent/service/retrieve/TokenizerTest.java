package com.rag.agent.service.retrieve;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3 项8：Tokenizer 两实现的分词输出兼容性 + 线程安全冒烟测试。
 * 不依赖 Spring 容器，纯构造实现类。
 */
class TokenizerTest {

    /**
     * jieba 默认分词器：中文按词切分，关键业务词应被切出。
     */
    @Test
    void jieba_segmentsChineseKeywords() {
        Tokenizer t = new JiebaTokenizer();
        List<String> words = t.segment("员工请假流程需要主管审批");
        assertNotNull(words);
        assertFalse(words.isEmpty(), "分词结果不应为空");
        // 业务关键词应作为独立词出现（BM25 召回靠词面命中）
        assertTrue(words.contains("请假"), "jieba 应切出「请假」，实际: " + words);
        assertTrue(words.contains("审批"), "jieba 应切出「审批」，实际: " + words);
    }

    /**
     * jieba：null/空白输入返回空列表（与 Bm25Index search 的空集分支约定一致）。
     */
    @Test
    void jieba_nullOrBlank_returnsEmpty() {
        Tokenizer t = new JiebaTokenizer();
        assertTrue(t.segment(null).isEmpty());
        assertTrue(t.segment("").isEmpty());
        assertEquals("jieba", t.name());
    }

    /**
     * HanLP：同样能把业务词切出，输出为 List&lt;String&gt;（与 jieba 输出同型，BM25 可直接替换）。
     */
    @Test
    void hanlp_segmentsChineseKeywords() {
        Tokenizer t = new HanlpTokenizer();
        List<String> words = t.segment("员工请假流程需要主管审批");
        assertNotNull(words);
        assertFalse(words.isEmpty(), "HanLP 分词结果不应为空（词典应已加载）");
        assertTrue(words.contains("请假"), "HanLP 应切出「请假」，实际: " + words);
        assertTrue(words.contains("审批"), "HanLP 应切出「审批」，实际: " + words);
        assertEquals("hanlp", t.name());
    }

    /**
     * HanLP：并发分词冒烟（生产推荐线程安全；多线程并发不串词/不抛异常）。
     */
    @Test
    void hanlp_threadSafe_concurrentSegment() {
        Tokenizer t = new HanlpTokenizer();
        int threads = 16;
        AtomicInteger failures = new AtomicInteger(0);
        List<Thread> ts = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread th = new Thread(() -> {
                try {
                    for (int j = 0; j < 20; j++) {
                        List<String> r = t.segment("发布窗口每周三22点，变更需要审批，回滚按预案执行");
                        if (r.isEmpty() || !r.contains("审批")) {
                            failures.incrementAndGet();
                        }
                    }
                } catch (Exception e) {
                    failures.incrementAndGet();
                }
            });
            ts.add(th);
            th.start();
        }
        for (Thread th : ts) {
            try { th.join(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        assertEquals(0, failures.get(), "HanLP 并发分词不应失败/串词");
    }
}
