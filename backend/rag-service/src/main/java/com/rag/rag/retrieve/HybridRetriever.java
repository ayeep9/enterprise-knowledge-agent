package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.retrieve.strategy.FusionOutcome;
import com.rag.rag.retrieve.strategy.RetrievalFusionStrategyFactory;
import com.rag.rag.vector.MilvusVectorStore;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * 混合检索编排器 HybridRetriever（P2 核心；P8 重构为策略编排 + 多级降级）
 * ----------------------------------------------------------------------------
 * P8 链路：
 *   用户问题
 *     → [通道] VectorRetriever：Embedding(bge-m3) → Milvus ANN topK（权限 filter 下推）
 *     → [通道] Bm25Retriever：jieba 分词 → 内存 BM25 topK（权限集合过滤）
 *     → [融合] FusionStrategy：rrf（默认）| weighted
 *     → [重排] RerankProcessor：bge-m3 语义余弦（默认）| demo | llm
 *     → 截断 rerank.top-n 返回。
 *
 * 多级降级（硬性约束 4）：
 *   1. 重排关闭 / 重排实现缺失 → 融合结果直接截断；
 *   2. 重排抛异常 → 熔断计数 +1，先尝试 demo 词重叠兜底，再不行返回融合排序；
 *   3. 连续失败达阈值 → 熔断打开（默认 30s），期间跳过重排，零延迟；
 *   4. 融合异常 / 混合链路异常 → 按 fallback.vector-only 回落纯向量（P7 基线）；
 *   5. 单通道异常 → 另一路单路融合，问答不中断。
 *
 * 观测（门禁①）：每请求打印
 *   [RetrievalPipeline] 召回明细（各通道片数）、融合明细（策略 + top3 分数）、
 *   重排前后 top3 对比、耗时。
 *
 * 演示代码（Demo）：单机内存 BM25 + 进程内熔断计数；
 * 生产推荐写法（Prod）：熔断状态外置（Resilience4j/Sentinel），检索指标上报 Prometheus。
 * ============================================================================
 */
@Slf4j
@Component
public class HybridRetriever {

    /** 向量通道（可插拔） */
    private final RetrievalChannel vectorChannel;

    /** 关键词通道（可插拔） */
    private final RetrievalChannel bm25Channel;

    /** 全部融合策略（按配置名挑选） */
    private final List<FusionStrategy> fusionStrategies;

    /** 全部重排处理器（bge-m3 + 旧实现适配器，按配置名挑选） */
    private final List<RerankProcessor> rerankProcessors;

    /** 检索参数管理器（热刷新） */
    private final RetrievalSettings settings;

    /** 检索配置（兼容字段/默认值来源） */
    private final RetrievalProperties props;

    /**
     * P21 融合策略工厂（可选 Bean）：存在时接管融合环节（SPI 多策略 / 降级兜底 / 打分埋点）；
     * 缺失（单测、`rag.retrieval.fusion.enabled=false` 裁剪）时走 P8 基线 `strategy.fuse(...)`。
     *
     * 用 setter 注入而非构造器参数：保持 7 参主构造器与 5 参兼容构造器签名不变，
     * 存量单测（HybridRetrieverDedupeTest / DegradeTest / RerankTest）零改动。
     */
    private RetrievalFusionStrategyFactory fusionFactory;

    /** 重排熔断器（按实现名隔离，进程内） */
    private final Map<String, Breaker> breakers = new ConcurrentHashMap<>();

    /**
     * Spring 构造注入（P8 主构造器）。
     *
     * @param vectorRetriever   向量通道
     * @param bm25Retriever     关键词通道
     * @param fusionStrategies  融合策略集合
     * @param rerankProcessors  重排处理器集合（bge-m3）
     * @param legacyRerankers   旧 Reranker 实现集合（demo/llm，适配后并入）
     * @param settings          检索参数管理器
     * @param props             检索配置
     */
    @Autowired
    public HybridRetriever(VectorRetriever vectorRetriever,
                           Bm25Retriever bm25Retriever,
                           List<FusionStrategy> fusionStrategies,
                           List<RerankProcessor> rerankProcessors,
                           List<Reranker> legacyRerankers,
                           RetrievalSettings settings,
                           RetrievalProperties props) {
        this.vectorChannel = vectorRetriever;
        this.bm25Channel = bm25Retriever;
        this.fusionStrategies = fusionStrategies;
        this.settings = settings;
        this.props = props;
        this.rerankProcessors = mergeProcessors(rerankProcessors, legacyRerankers);
    }

    /**
     * P2 兼容构造器（单测与不依赖 Spring 的场景）。
     *
     * @param embeddingClient Embedding 客户端
     * @param vectorStore     Milvus 存储
     * @param bm25Index       BM25 索引
     * @param props           检索配置
     * @param rerankers       旧 Reranker 实现集合
     */
    public HybridRetriever(EmbeddingClient embeddingClient,
                           MilvusVectorStore vectorStore,
                           Bm25Index bm25Index,
                           RetrievalProperties props,
                           List<Reranker> rerankers) {
        this(new VectorRetriever(embeddingClient, vectorStore),
                new Bm25Retriever(bm25Index),
                List.of(new RrfFusionStrategy(), new WeightedFusionStrategy()),
                List.of(),
                rerankers,
                RetrievalSettings.fixed(props),
                props);
    }

    /**
     * P21：注入融合策略工厂（可选）。
     *
     * @param fusionFactory SPI 工厂；容器内不存在该 Bean 时保持 null，自动回到基线融合
     */
    @Autowired(required = false)
    public void setFusionFactory(RetrievalFusionStrategyFactory fusionFactory) {
        this.fusionFactory = fusionFactory;
        log.info("[RetrievalPipeline] 融合策略工厂{}", fusionFactory == null
                ? "缺失，使用 P8 基线融合逻辑" : "已装配（P21 SPI 多策略生效）");
    }

    /**
     * 合并新处理器与旧实现适配器（新处理器优先，同名去重）。
     *
     * @param processors      新处理器
     * @param legacyRerankers 旧实现
     * @return 合并后的处理器列表
     */
    private static List<RerankProcessor> mergeProcessors(List<RerankProcessor> processors, List<Reranker> legacyRerankers) {
        List<RerankProcessor> merged = new ArrayList<>();
        if (processors != null) {
            merged.addAll(processors);
        }
        if (legacyRerankers != null) {
            for (Reranker r : legacyRerankers) {
                boolean exists = merged.stream().anyMatch(p -> p.name().equalsIgnoreCase(r.name()));
                if (!exists) {
                    merged.add(new LegacyRerankerProcessor(r));
                }
            }
        }
        return merged;
    }

    /**
     * 混合检索主入口。
     *
     * @param query         用户问题（或 QueryAnalyzer 改写后的查询）
     * @param visibleDocIds 当前用户可见 doc_id 集合
     * @return 精排后片段（按相关性降序，长度 ≤ rerank.top-n）
     */
    public List<HybridChunk> retrieve(String query, Set<Long> visibleDocIds) {
        if (!PermissionFilter.hasAnyVisibleDoc(visibleDocIds)) {
            return List.of();
        }
        RetrievalParams p = settings.current();
        if (!p.hybridEnabled()) {
            return vectorOnly(query, visibleDocIds, p);
        }
        long t0 = System.currentTimeMillis();

        // ===== 双路召回（各自异常隔离，单路失败不阻断另一路） =====
        Map<String, HybridChunk> pool = new LinkedHashMap<>();
        List<String> vectorIds = new ArrayList<>();
        List<String> bm25Ids = new ArrayList<>();
        int vectorHits = recallVector(query, visibleDocIds, p, pool, vectorIds);
        int bm25Hits = recallBm25(query, visibleDocIds, p, pool, bm25Ids);

        if (pool.isEmpty()) {
            log.warn("[RetrievalPipeline] query={} 双路均无召回(vector={}, bm25={})，返回空",
                    query, vectorHits, bm25Hits);
            return List.of();
        }

        // ===== 融合（P21：SPI 工厂接管，缺省走 P8 基线策略）=====
        FusionStrategy strategy = pickFusionStrategy(p.fusionStrategy());
        List<HybridChunk> fused;
        String usedStrategy = strategy.name();
        try {
            if (fusionFactory != null) {
                FusionOutcome outcome = fusionFactory.fuse(pool, vectorIds, bm25Ids, p, strategy);
                fused = outcome.chunks();
                usedStrategy = outcome.strategyName();
            } else {
                fused = strategy.fuse(pool, vectorIds, bm25Ids, p);
            }
        } catch (Exception e) {
            log.warn("[RetrievalPipeline] 融合策略 {} 异常，按 fallback.vector-only={} 处理: {}",
                    strategy.name(), p.fallbackVectorOnly(), e.getMessage());
            return p.fallbackVectorOnly() ? vectorOnly(query, visibleDocIds, p) : sortedByVectorScore(pool);
        }
        log.info("[RetrievalPipeline] query={} hybrid=true 策略={} 向量{}片 BM25{}片 融合{}片 耗时{}ms top3={}",
                query, usedStrategy, vectorIds.size(), bm25Ids.size(), fused.size(),
                System.currentTimeMillis() - t0, brief(fused, 3));

        // ===== 内容去重（同一文档多副本上传 / 多 docId 同内容时保留最高排名，释放 topN 名额） =====
        fused = dedupeByContent(fused);

        // ===== 重排（可关闭 / 可熔断 / 可降级） =====
        if (!p.rerankEnabled()) {
            log.info("[RetrievalPipeline] 重排已关闭(rerank.enabled=false)，融合排序直接截取 top{}", p.rerankTopN());
            return truncate(fused, p.rerankTopN());
        }
        RerankProcessor processor = pickRerankProcessor(p);
        if (processor == null) {
            log.warn("[RetrievalPipeline] 未找到重排实现 model={} / reranker={}，降级为融合排序",
                    p.rerankModel(), p.reranker());
            return truncate(fused, p.rerankTopN());
        }
        List<HybridChunk> reranked = runRerank(query, processor, fused, p, t0);
        log.info("[RetrievalPipeline] query={} 最终返回{}片 总耗时{}ms",
                query, Math.min(reranked.size(), p.rerankTopN()), System.currentTimeMillis() - t0);
        return truncate(reranked, p.rerankTopN());
    }

    /**
     * 纯向量模式（hybrid.enabled=false 或融合异常回落），行为对齐 P7 基线。
     *
     * @param query         查询
     * @param visibleDocIds 可见文档
     * @param p             生效参数
     * @return 按向量分降序的片段（≤ rerank.top-n）
     */
    private List<HybridChunk> vectorOnly(String query, Set<Long> visibleDocIds, RetrievalParams p) {
        try {
            List<ScoredChunk> hits = vectorChannel.recall(query, visibleDocIds, p.vectorTopK());
            List<HybridChunk> out = new ArrayList<>(hits.size());
            for (ScoredChunk h : hits) {
                out.add(new HybridChunk(h.docId(), h.chunkIndex(), h.title(), h.content(),
                        h.score(), 0.0, h.score(), "vector"));
            }
            log.info("[RetrievalPipeline] query={} hybrid=false 纯向量召回{}片（P7 基线）top3={}",
                    query, out.size(), brief(out, 3));
            return truncate(out, p.rerankTopN());
        } catch (Exception e) {
            log.warn("[RetrievalPipeline] 纯向量召回失败: {}", e.getMessage());
            if (!p.fallbackVectorOnly()) {
                return List.of();
            }
            // 兜底：向量不可用时退 BM25 单路（仅按 BM25 分排序，不做融合/重排）
            try {
                List<ScoredChunk> bhits = bm25Channel.recall(query, visibleDocIds, p.bm25TopK());
                List<HybridChunk> out = new ArrayList<>(bhits.size());
                for (ScoredChunk h : bhits) {
                    out.add(new HybridChunk(h.docId(), h.chunkIndex(), h.title(), h.content(),
                            0.0, h.score(), h.score(), "bm25"));
                }
                log.warn("[RetrievalPipeline] 向量不可用，兜底 BM25 单路返回{}片", out.size());
                return truncate(out, p.rerankTopN());
            } catch (Exception e2) {
                log.warn("[RetrievalPipeline] 兜底 BM25 亦失败，返回空: {}", e2.getMessage());
                return List.of();
            }
        }
    }

    /**
     * 向量通道召回并写入片段池。
     *
     * @return 命中片数（异常返回 0）
     */
    private int recallVector(String query, Set<Long> visible, RetrievalParams p,
                             Map<String, HybridChunk> pool, List<String> ids) {
        try {
            List<ScoredChunk> hits = vectorChannel.recall(query, visible, p.vectorTopK());
            for (ScoredChunk h : hits) {
                String id = h.docId() + ":" + h.chunkIndex();
                ids.add(id);
                pool.put(id, new HybridChunk(h.docId(), h.chunkIndex(), h.title(), h.content(),
                        h.score(), 0.0, 0.0, "vector"));
            }
            return hits.size();
        } catch (Exception e) {
            log.warn("[RetrievalPipeline] 向量通道异常，降级为 BM25 单路: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * BM25 通道召回并合并进片段池（两路同时命中标记 source=both）。
     *
     * @return 命中片数（异常返回 0）
     */
    private int recallBm25(String query, Set<Long> visible, RetrievalParams p,
                           Map<String, HybridChunk> pool, List<String> ids) {
        try {
            List<ScoredChunk> hits = bm25Channel.recall(query, visible, p.bm25TopK());
            for (ScoredChunk h : hits) {
                String id = h.docId() + ":" + h.chunkIndex();
                ids.add(id);
                pool.merge(id,
                        new HybridChunk(h.docId(), h.chunkIndex(), h.title(), h.content(),
                                0.0, h.score(), 0.0, "bm25"),
                        (oldN, newN) -> new HybridChunk(oldN.docId(), oldN.chunkIndex(), oldN.title(),
                                oldN.content(), oldN.vectorScore(), newN.bm25Score(), 0.0, "both"));
            }
            return hits.size();
        } catch (Exception e) {
            log.warn("[RetrievalPipeline] BM25 通道异常，降级为向量单路: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 执行重排（含熔断与降级）。
     *
     * @param query     查询
     * @param processor 选中实现
     * @param fused     融合结果
     * @param p         生效参数
     * @param t0        起始时间戳
     * @return 重排结果；失败时返回融合结果
     */
    private List<HybridChunk> runRerank(String query, RerankProcessor processor, List<HybridChunk> fused,
                                        RetrievalParams p, long t0) {
        Breaker breaker = breakers.computeIfAbsent(processor.name(), k -> new Breaker());
        if (!breaker.allow()) {
            log.warn("[RetrievalPipeline] rerank={} 熔断中(剩余{}s)，跳过重排直接用融合排序",
                    processor.name(), breaker.remainingSeconds());
            return fused;
        }
        try {
            List<HybridChunk> out = processor.rerank(query, fused);
            breaker.onSuccess();
            log.info("[RetrievalPipeline] 重排完成 rerank={} 候选{}片 前后对比 top3: {} -> {} 耗时{}ms",
                    processor.name(), fused.size(), brief(fused, 3),
                    brief(out == null ? fused : out, 3), System.currentTimeMillis() - t0);
            return out == null ? fused : out;
        } catch (Exception e) {
            breaker.onFailure(p.breakerThreshold(), p.breakerCooldownSeconds());
            log.warn("[RetrievalPipeline] 重排失败 rerank={} 连续失败{}次，降级处理: {}",
                    processor.name(), breaker.failures(), e.getMessage());
            return fallbackRerank(query, processor, fused);
        }
    }

    /**
     * 重排降级：优先 demo 词重叠（本地零依赖），再退融合排序。
     *
     * @param query     查询
     * @param failed    失败的重排实现
     * @param fused     融合结果
     * @return 兜底排序结果
     */
    private List<HybridChunk> fallbackRerank(String query, RerankProcessor failed, List<HybridChunk> fused) {
        RerankProcessor demo = pickRerankByName("demo");
        if (demo != null && !demo.name().equalsIgnoreCase(failed.name())) {
            try {
                List<HybridChunk> out = demo.rerank(query, fused);
                log.warn("[RetrievalPipeline] rerank={} 不可用，回退 demo 词重叠重排", failed.name());
                return out == null ? fused : out;
            } catch (Exception e) {
                log.warn("[RetrievalPipeline] demo 兜底重排亦失败: {}", e.getMessage());
            }
        }
        log.warn("[RetrievalPipeline] 重排全面降级，返回融合排序（问答不受影响）");
        return fused;
    }

    /**
     * 按配置选择融合策略。
     *
     * @param name 策略名
     * @return 命中的策略；未命中回退首个（或 rrf 实现）
     */
    private FusionStrategy pickFusionStrategy(String name) {
        for (FusionStrategy s : fusionStrategies) {
            if (s.name().equalsIgnoreCase(name)) {
                return s;
            }
        }
        for (FusionStrategy s : fusionStrategies) {
            if ("rrf".equalsIgnoreCase(s.name())) {
                return s;
            }
        }
        throw new IllegalStateException("无可用融合策略: " + name);
    }

    /**
     * 按配置选择重排实现：rerank.model 优先，回落旧字段 reranker。
     *
     * @param p 生效参数
     * @return 命中的实现；无则 null
     */
    private RerankProcessor pickRerankProcessor(RetrievalParams p) {
        RerankProcessor byModel = pickRerankByName(p.rerankModel());
        if (byModel != null) {
            return byModel;
        }
        return pickRerankByName(p.reranker());
    }

    /**
     * 按名查找重排实现。
     *
     * @param name 实现名
     * @return 命中的实现；无则 null
     */
    private RerankProcessor pickRerankByName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        for (RerankProcessor r : rerankProcessors) {
            if (r.name().equalsIgnoreCase(name.trim())) {
                return r;
            }
        }
        return null;
    }

    /**
     * 按向量分降序兜底排序。
     *
     * @param pool 片段池
     * @return 排序结果
     */
    private List<HybridChunk> sortedByVectorScore(Map<String, HybridChunk> pool) {
        List<HybridChunk> out = new ArrayList<>(pool.values());
        out.sort(Comparator.comparingDouble(HybridChunk::vectorScore).reversed());
        return out;
    }

    /**
     * 按内容去重：相同内容（空白归一后）只保留排名最高的一片，其余丢弃。
     * <p>P8 修复：知识库存在同一文档多副本（同内容多 docId）时，融合结果会被
     * 各副本的同序号片段占满 topN，导致片段多样性下降、作答证据被挤出上下文。</p>
     *
     * @param fused 融合结果（按排名升序）
     * @return 去重后的新列表（保持原顺序）
     */
    private List<HybridChunk> dedupeByContent(List<HybridChunk> fused) {
        if (fused == null || fused.size() < 2) {
            return fused;
        }
        Map<String, HybridChunk> unique = new LinkedHashMap<>();
        int removed = 0;
        for (HybridChunk c : fused) {
            String key = contentKey(c);
            if (unique.putIfAbsent(key, c) != null) {
                removed++;
            }
        }
        if (removed == 0) {
            return fused;
        }
        log.info("[RetrievalPipeline] 融合内容去重 {} 片（多副本同内容），剩余{}片",
                removed, unique.size());
        return new ArrayList<>(unique.values());
    }

    /**
     * 内容指纹：空白归一后作为去重键；空内容退化为 docId:chunkIndex 保证唯一。
     *
     * @param chunk 片段
     * @return 去重键
     */
    private String contentKey(HybridChunk chunk) {
        String content = chunk.content();
        if (content == null || content.isBlank()) {
            return "#" + chunk.docId() + ":" + chunk.chunkIndex();
        }
        return content.replaceAll("\\s+", " ").trim();
    }

    /**
     * 截断到 topN（不修改入参）。
     *
     * @param list 列表
     * @param topN 条数
     * @return 截断后的新列表
     */
    private List<HybridChunk> truncate(List<HybridChunk> list, int topN) {
        if (list == null || list.isEmpty()) {
            return list == null ? List.of() : list;
        }
        return list.size() > topN ? new ArrayList<>(list.subList(0, topN)) : list;
    }

    /**
     * 片段摘要（观测日志用）。
     *
     * @param list 片段列表
     * @param n    取前 n 条
     * @return "id(source,score), ..." 形式
     */
    private String brief(List<HybridChunk> list, int n) {
        if (list == null) {
            return "[]";
        }
        return list.stream().limit(n)
                .map(c -> c.id() + "(" + c.source() + "," + String.format("%.4f", c.rrfScore()) + ")")
                .toList().toString();
    }

    /**
     * 重排熔断器（按实现名隔离）。
     */
    private static final class Breaker {

        /** 连续失败次数 */
        private int failures;

        /** 熔断打开截止时间戳（ms） */
        private volatile long openUntil;

        /**
         * 当前是否允许调用。
         *
         * @return true=允许（熔断未打开或已过冷却期）
         */
        synchronized boolean allow() {
            return System.currentTimeMillis() >= openUntil;
        }

        /**
         * 剩余冷却秒数。
         *
         * @return 秒（向上取整，最小 0）
         */
        synchronized long remainingSeconds() {
            long left = openUntil - System.currentTimeMillis();
            return left <= 0 ? 0 : (left + 999) / 1000;
        }

        /** 成功：清零计数并关闭熔断。 */
        synchronized void onSuccess() {
            failures = 0;
            openUntil = 0;
        }

        /**
         * 失败：累计计数，达阈值则打开熔断。
         *
         * @param threshold 阈值
         * @param cooldown  冷却秒数
         */
        synchronized void onFailure(int threshold, int cooldown) {
            failures++;
            if (failures >= threshold) {
                openUntil = System.currentTimeMillis() + cooldown * 1000L;
                log.warn("[RetrievalPipeline] 重排熔断打开 {}s（连续失败{}次）", cooldown, failures);
            }
        }

        /**
         * 连续失败次数。
         *
         * @return 次数
         */
        synchronized int failures() {
            return failures;
        }
    }
}