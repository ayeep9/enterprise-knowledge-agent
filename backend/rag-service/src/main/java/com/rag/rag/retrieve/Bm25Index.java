package com.rag.rag.retrieve;

import com.rag.rag.vector.MilvusVectorStore;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
 * P9 持久化（依赖风险闭环）：
 *   - {@link Bm25PersistStore} 在启动时把磁盘快照整体加载回内存索引（进程重启/被 kill 后
 *     无需重新上传文档，关键词路立即可用），并在每次索引变更后原子重写快照；
 *   - 开关 rag.bm25.persist.enabled=false 时完全不读写文件，退化为 P8 的纯内存行为。
 *   - 日志标识 [Bm25Persist]：加载耗时、索引版本、落盘行数。
 *
 * 演示代码（Demo）：
 *   - 内存 List 存储 + 本地文件快照（进程内计算，重启由快照恢复）；
 *   - 每次查询现算 df/avgdl，适合演示规模（百级片段）；
 * 生产推荐写法（Prod）：
 *   - 倒排索引交给 Lucene/ES（权限过滤下推为 query filter），或「内存索引 + 增量 WAL」；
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

    /** P9 持久化存储（可为 null：纯内存单测场景） */
    private final Bm25PersistStore persist;

    /** 当前索引版本（落盘 sha256 前 12 位 / empty / loaded-xxx），供状态查询与日志定位 */
    private volatile String indexVersion = "empty";

    /**
     * Spring 构造注入（P9：同时注入持久化存储）。
     *
     * @param tokenizer 生效分词器
     * @param persist   BM25 持久化存储
     */
    @Autowired
    public Bm25Index(Tokenizer tokenizer, Bm25PersistStore persist) {
        this.tokenizer = tokenizer;
        this.persist = persist;
        log.info("[Bm25Index] 分词器 = {}，BM25 索引就绪（持久化={}）",
                tokenizer.name(), persist != null && persist.enabled() ? "on" : "off");
    }

    /**
     * 纯内存构造器（单测/无持久化场景；P8 基线单测 new Bm25Index(new JiebaTokenizer()) 保持可用）。
     *
     * @param tokenizer 生效分词器
     */
    public Bm25Index(Tokenizer tokenizer) {
        this(tokenizer, null);
    }

    /**
     * 启动时从磁盘快照恢复索引（P9 门禁③：进程重启后无需重新上传文档）。
     */
    @PostConstruct
    public void restoreFromDisk() {
        loadFromPersistence();
    }

    /**
     * 从磁盘快照加载索引（幂等：重复调用会先用快照重建内存索引）。
     *
     * @return 加载的切片数（0=无快照/持久化关闭）
     */
    public synchronized int loadFromPersistence() {
        if (persist == null) {
            return 0;
        }
        if (!persist.enabled()) {
            log.info("[Bm25Persist] 持久化开关关闭（{}），跳过索引加载", Bm25PersistStore.ENABLED_KEY);
            return 0;
        }
        try {
            Bm25PersistStore.LoadResult lr = persist.load();
            if (!lr.found() || lr.rows().isEmpty()) {
                indexVersion = "empty";
                log.info("[Bm25Persist] 无可用快照，索引从空开始（文件={} 耗时={}ms）",
                        lr.file().toAbsolutePath(), lr.elapsedMs());
                return 0;
            }
            docs.clear();
            for (Bm25PersistStore.Row row : lr.rows()) {
                docs.add(new Doc(row.docId(), row.chunkIndex(), row.title(), row.content(),
                        segment(row.title(), row.content())));
            }
            indexVersion = lr.version();
            log.info("[Bm25Persist] 索引加载完成 文件={} 切片数={} 版本={} 耗时={}ms",
                    lr.file().toAbsolutePath(), docs.size(), indexVersion, lr.elapsedMs());
            return docs.size();
        } catch (Exception e) {
            log.warn("[Bm25Persist] 索引加载失败（按空索引运行，不影响启动）: {}", e.getMessage());
            return 0;
        }
    }

    /** 当前索引切片数（/internal 状态查询用）。 */
    public synchronized int size() {
        return docs.size();
    }

    /** 当前索引版本标识（empty / 落盘 sha256 前 12 位）。 */
    public String indexVersion() {
        return indexVersion;
    }

    /** 持久化开关当前是否生效（/internal/bm25/status 用）。 */
    public boolean persistEnabled() {
        return persist != null && persist.enabled();
    }

    /** 持久化快照文件绝对路径（未启用/无持久化组件时返回 null）。 */
    public String persistFile() {
        if (persist == null) {
            return null;
        }
        try {
            return persist.file().toAbsolutePath().toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 全量重建索引（运维脚本 /internal/bm25/rebuild 用：从 Milvus 反查全部切片后调用）。
     *
     * @param rows 全部切片行
     * @return 重建后的切片数
     */
    public synchronized int rebuild(List<MilvusVectorStore.ChunkRow> rows) {
        docs.clear();
        if (rows != null) {
            for (MilvusVectorStore.ChunkRow r : rows) {
                docs.add(new Doc(r.docId(), r.chunkIndex(), r.title(), r.content(),
                        segment(r.title(), r.content())));
            }
        }
        indexVersion = "rebuilt-" + System.currentTimeMillis();
        log.info("[Bm25Index] 全量重建完成 切片数={}", docs.size());
        persistNow();
        return docs.size();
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
            docs.add(new Doc(r.docId(), r.chunkIndex(), r.title(), r.content(),
                    segment(r.title(), r.content())));
        }
        log.info("[Bm25Index] 增量索引 {} 片, 当前总量={}", rows.size(), docs.size());
        // P9：增量索引后原子重写磁盘快照（重启即可加载，无需重新上传文档）
        persistNow();
    }

    /**
     * 按文档移除全部切片索引（删除文档链路钩子调用）。
     *
     * @param docId 文档 ID
     */
    public synchronized void removeByDocId(long docId) {
        docs.removeIf(d -> d.docId == docId);
        log.info("[Bm25Index] 移除 docId={} 索引, 当前总量={}", docId, docs.size());
        persistNow();
    }

    /**
     * P20：按 (docId, chunkIndex) 从内存索引取回切片正文（缓存命中后的水合来源）。
     * <p>硬约束 4 要求缓存不落地大文本，因此命中缓存后必须回到真实分片存储取正文。
     * BM25 索引里同时持有 title/content，绝大多数命中可直接在此完成水合；
     * 未命中（如 BM25 持久化关闭且进程刚重启）再由调用方回落 Milvus 反查。</p>
     *
     * @param docId      文档 ID
     * @param chunkIndex 片段序号
     * @return 切片行（vector=null）；未命中返回 null
     */
    public synchronized MilvusVectorStore.ChunkRow chunkOf(long docId, int chunkIndex) {
        for (Doc d : docs) {
            if (d.docId == docId && d.chunkIndex == chunkIndex) {
                return new MilvusVectorStore.ChunkRow(d.docId, d.chunkIndex, d.content, d.title, null);
            }
        }
        return null;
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
     * 标题 + 正文一起参与分词（标题词权重天然经 BM25 idf 放大）。
     *
     * @param title   标题
     * @param content 正文
     * @return 分词结果
     */
    private List<String> segment(String title, String content) {
        String text = (title == null ? "" : title) + "。" + (content == null ? "" : content);
        return tokenizer.segment(text);
    }

    /**
     * 把当前内存索引整体原子落盘（持久化关闭/无存储时静默跳过，失败只告警）。
     */
    private void persistNow() {
        if (persist == null || !persist.enabled()) {
            return;
        }
        try {
            List<Bm25PersistStore.Row> rows = new ArrayList<>(docs.size());
            for (Doc d : docs) {
                rows.add(new Bm25PersistStore.Row(d.docId, d.chunkIndex, d.title, d.content));
            }
            Bm25PersistStore.SaveResult sr = persist.save(rows);
            indexVersion = sr.version();
            log.info("[Bm25Persist] 索引落盘完成 行数={} 版本={} 耗时={}ms 文件={}",
                    sr.rows(), sr.version(), sr.elapsedMs(), sr.file().toAbsolutePath());
        } catch (Exception e) {
            log.warn("[Bm25Persist] 索引落盘失败（内存索引仍可用）: {}", e.getMessage());
        }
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
