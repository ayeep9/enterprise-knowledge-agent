package com.rag.agent.service.retrieve;

import com.rag.agent.service.vector.MilvusVectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * BM25 内存倒排索引（P2 混合检索：关键词路）
 * ----------------------------------------------------------------------------
 * 职责：
 *   对「文档切片」建立内存级倒排索引，用 Okapi BM25 打分提供关键词召回，
 *   与 Milvus 向量召回互补（向量擅长语义、BM25 擅长专有名词/编号命中）。
 *
 * 分词依赖（P3 项8 起）：由 {@link Tokenizer} 抽象注入——默认 jieba
 *   （com.huaban:jieba-analysis:1.0.2），可配置切换 HanLP（rag.retrieval.tokenizer=hanlp）。
 *   注意：jieba-analysis 官方已多年停止维护；切换分词器后须重建索引（重启+重传文档）。
 *
 * 演示代码（Demo）：
 *   - 纯内存 List 存储，进程重启即失（重启后需重新上传文档重建，或走 ES 持久化）；
 *   - 每次查询现算 df/avgdl，适合演示规模（百级片段）；
 * 生产推荐写法（Prod）：
 *   - 持久化倒排索引（ES/OpenSearch），权限过滤下推为 ES query filter；
 *   - df/avgdl 增量维护而非全量现算。
 */
@Slf4j
@Component
public class Bm25Index {

    /** BM25 参数 k1（词频饱和系数，经典取值 1.2~2.0） */
    private static final double K1 = 1.5;

    /** BM25 参数 b（长度归一化强度，经典取值 0.75） */
    private static final double B = 0.75;

    /** 中文分词器（P3 项8：按 rag.retrieval.tokenizer 注入 jieba 或 hanlp，线程安全） */
    private final Tokenizer tokenizer;

    /** 内存文档表（演示规模：百级片段，同步锁保护） */
    private final List<Doc> docs = Collections.synchronizedList(new ArrayList<>());

    /**
     * Spring 构造注入（P3 项8：注入 @Primary 的 Tokenizer；单测可直接 new JiebaTokenizer()）。
     *
     * @param tokenizer 生效分词器
     */
    public Bm25Index(Tokenizer tokenizer) {
        this.tokenizer = tokenizer;
        log.info("[Bm25Index] 分词器 = {}，BM25 内存索引就绪", tokenizer.name());
    }

    /**
     * 批量建立切片索引（DocService 上传链路钩子调用）。
     *
     * @param rows Milvus 写入的同一批切片行
     */
    public synchronized void indexRows(List<MilvusVectorStore.ChunkRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        for (MilvusVectorStore.ChunkRow r : rows) {
            // 演示代码：标题 + 正文一起参与分词（标题词权重天然经 BM25 idf 放大）
            String text = (r.title() == null ? "" : r.title()) + "。" + r.content();
            docs.add(new Doc(r.docId(), r.chunkIndex(), r.title(), r.content(),
                    tokenizer.segment(text)));
        }
        log.info("[Bm25Index] 增量索引 {} 片, 当前总量={}", rows.size(), docs.size());
    }

    /**
     * 按文档移除全部切片索引（删除文档链路钩子调用）。
     *
     * @param docId 文档 ID
     */
    public synchronized void removeByDocId(long docId) {
        docs.removeIf(d -> d.docId == docId);
        log.info("[Bm25Index] 移除 docId={} 索引, 当前总量={}", docId, docs.size());
    }

    /**
     * BM25 检索（内存计算 + 权限过滤）。
     *
     * @param query          用户问题
     * @param visibleDocIds  用户可见 doc_id 集合（不可见片段不参与打分）
     * @param topK           返回条数
     * @return 按 BM25 分降序的候选片段
     */
    public synchronized List<ScoredChunk> search(String query, Set<Long> visibleDocIds, int topK) {
        List<String> qTokens = tokenizer.segment(query == null ? "" : query);
        if (qTokens.isEmpty() || docs.isEmpty()) {
            return List.of();
        }
        // 1) 现算 df 与 avgdl（演示规模可接受；生产改为增量维护）
        int n = docs.size();
        Map<String, Integer> df = new HashMap<>();
        double totalLen = 0;
        for (Doc d : docs) {
            totalLen += d.tokens.size();
            Set<String> seen = new HashSet<>(d.tokens);
            for (String t : seen) {
                df.merge(t, 1, Integer::sum);
            }
        }
        double avgdl = totalLen / n;

        // 2) 逐文档 Okapi BM25 打分
        List<ScoredChunk> scored = new ArrayList<>();
        for (Doc d : docs) {
            // 权限过滤：内存侧二次过滤（向量侧已下推 Milvus filter，此处双保险）
            if (visibleDocIds != null && !visibleDocIds.isEmpty() && !visibleDocIds.contains(d.docId)) {
                continue;
            }
            Map<String, Integer> tf = new HashMap<>();
            for (String t : d.tokens) {
                tf.merge(t, 1, Integer::sum);
            }
            double score = 0;
            for (String t : qTokens) {
                int f = tf.getOrDefault(t, 0);
                if (f == 0) {
                    continue;
                }
                int nt = df.getOrDefault(t, 0);
                // idf（BM25+ 平滑形式，避免 df=0 出现负值）
                double idf = Math.log(1 + (n - nt + 0.5) / (nt + 0.5));
                double norm = f + K1 * (1 - B + B * d.tokens.size() / avgdl);
                score += idf * f * (K1 + 1) / norm;
            }
            if (score > 0) {
                scored.add(new ScoredChunk(d.docId, d.chunkIndex, d.title, d.content, score));
            }
        }
        // 3) 排序截取
        scored.sort(Comparator.comparingDouble(ScoredChunk::score).reversed());
        return scored.size() > topK ? new ArrayList<>(scored.subList(0, topK)) : scored;
    }

    /**
     * 索引内文档条目（record 不可变）。
     *
     * @param docId      文档 ID
     * @param chunkIndex 片段序号
     * @param title      标题
     * @param content    正文
     * @param tokens     jieba 分词结果
     */
    private record Doc(long docId, int chunkIndex, String title, String content, List<String> tokens) {
    }
}
