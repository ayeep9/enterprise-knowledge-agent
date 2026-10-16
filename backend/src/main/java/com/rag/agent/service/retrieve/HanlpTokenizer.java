package com.rag.agent.service.retrieve;

import com.hankcs.hanlp.HanLP;
import com.hankcs.hanlp.seg.common.Term;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * HanLP 分词器实现 HanlpTokenizer（P3 项8：候选替代分词器，默认关闭）
 * ----------------------------------------------------------------------------
 * 依赖：com.hankcs:hanlp:portable-1.8.6（Maven Central 核实 2026-10-15：
 *       2024-12-28 发布，Apache-2.0，~8MB jar 内置简体词典，零运行时依赖）。
 *
 * 关键特性（评估结论见 docs/prod-p3.md 项8）：
 *   - 纯 Java，无 JNI/系统库依赖；
 *   - 词典随 portable jar 内置，首次 segment 调用时从 classpath 加载（懒加载，
 *     加载耗时实测见 prod-p3.md；加载后词典只读）；
 *   - 线程安全：HanLP.segment 使用全局静态词典与无状态维特比切分，官方 FAQ 明确
 *     可多线程并发调用；单测 HanlpTokenizerTest 含并发冒烟。
 *
 * 启用方式：rag.retrieval.tokenizer=hanlp（切换后须重建 BM25 索引：重启 + 重传文档，
 * 内存倒排里缓存的 token 必须与新分词器切分口径一致）。
 */
@Slf4j
public class HanlpTokenizer implements Tokenizer {

    /** 词典是否已加载（懒加载标记，仅用于首次加载日志） */
    private volatile boolean loaded = false;

    @Override
    public String name() {
        return "hanlp";
    }

    @Override
    public List<String> segment(String text) {
        if (text == null || text.isEmpty()) {
            return new ArrayList<>();
        }
        long t0 = System.currentTimeMillis();
        // HanLP.segment：全局静态分词器（维特比最短路），线程安全
        List<Term> terms = HanLP.segment(text);
        List<String> words = new ArrayList<>(terms.size());
        for (Term t : terms) {
            // Term.word 为切出的词语；过滤纯空白词（保留英文/数字串，与 jieba 口径对齐）
            if (t.word != null && !t.word.isBlank()) {
                words.add(t.word);
            }
        }
        if (!loaded) {
            loaded = true;
            log.info("[HanlpTokenizer] HanLP 词典首次加载完成（含首词切分耗时 {}ms），"
                    + "portable-1.8.6 内置简体词典可用", System.currentTimeMillis() - t0);
        }
        return words;
    }
}
