package com.rag.agent.service.retrieve;

import java.util.List;

/**
 * ============================================================================
 * 中文分词器抽象 Tokenizer（P3 项8：jieba-analysis 替代评估的落地接口）
 * ----------------------------------------------------------------------------
 * 背景：BM25 内存索引与 demo Reranker 此前硬编码 com.huaban:jieba-analysis:1.0.2
 * （Maven Central 核实：该版本 2015-06 发布，之后 11 年无更新，无活跃 fork 发布到中央仓库）。
 * 本接口把「分词」从 BM25/精排逻辑中解耦，可在不改动检索主链路（索引构建/查询流程）
 * 的前提下切换实现。
 *
 * 现有实现：
 *   - JiebaTokenizer  （name=jieba，默认，保持既有分词行为与召回效果不变）
 *   - HanlpTokenizer  （name=hanlp，com.hankcs:hanlp:portable-1.8.6，Apache-2.0）
 *
 * 兼容性约束（两个实现必须遵守）：
 *   - 输入任意字符串（含 null/空白），输出「词语列表」；空白输入返回空列表；
 *   - 线程安全：BM25 search 为 synchronized 单入口，但 Reranker 在 RRF 后同线程调用，
 *     实现自身必须保证多线程并发 segment 不抛异常、不串词；
 *   - 输出粒度与 jieba sentenceProcess 对齐：中文按词切分、英文/数字按连续串整体成词，
 *     这样 BM25 倒排索引从旧分词器迁移到新分词器时，打分公式无需改动。
 *
 * 演示代码（Demo）：运行期切换配置即换实现；
 * 生产推荐写法（Prod）：
 *   - 切换分词器属于「索引格式变更」——BM25 内存索引里缓存的是旧分词器切出的 token，
 *     换分词器后必须重启并重新上传/重建索引，否则查询与索引 token 空间不一致；
 *   - 数据规模上来后直接把 BM25 路换成 Elasticsearch/OpenSearch 的中文分词插件（IK），
 *     本抽象随之退役。
 */
public interface Tokenizer {

    /**
     * 分词器名（与配置 rag.retrieval.tokenizer 对应：jieba / hanlp，大小写不敏感）。
     *
     * @return 实现名
     */
    String name();

    /**
     * 把一段文本切分为词语列表。
     *
     * @param text 原始文本（可为 null/空白）
     * @return 词语列表（不改写原文大小写；空白输入返回空列表）
     */
    List<String> segment(String text);
}
