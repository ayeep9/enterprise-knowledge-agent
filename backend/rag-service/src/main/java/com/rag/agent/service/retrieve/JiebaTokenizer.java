package com.rag.agent.service.retrieve;

import com.huaban.analysis.jieba.JiebaSegmenter;

import java.util.List;

/**
 * ============================================================================
 * jieba 分词器实现 JiebaTokenizer（P3 项8：默认分词器，保持既有行为）
 * ----------------------------------------------------------------------------
 * 包装 com.huaban:jieba-analysis:1.0.2 的静态 JiebaSegmenter。
 * 线程安全：JiebaSegmenter.sentenceProcess 内部无共享可变状态（词典为只读加载），
 * 与原 Bm25Index 里 static SEG 的用法一致。
 *
 * 生产推荐写法（Prod）：jieba-analysis 已 11 年未维护（Maven Central 核实 2026-10-15：
 * 最后版本 1.0.2 发布于 2015-06），生产环境建议通过 rag.retrieval.tokenizer=hanlp
 * 切换到 HanLP（见 HanlpTokenizer），或直接上 ES/OpenSearch 中文分词插件。
 */
public class JiebaTokenizer implements Tokenizer {

    /** jieba 分词器实例（线程安全，全局复用，词典类加载时只读装载） */
    private static final JiebaSegmenter SEG = new JiebaSegmenter();

    @Override
    public String name() {
        return "jieba";
    }

    @Override
    public List<String> segment(String text) {
        // jieba sentenceProcess 容忍 null，这里统一按空串处理，返回空列表
        return SEG.sentenceProcess(text == null ? "" : text);
    }
}
