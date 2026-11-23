package com.rag.rag.retrieve.strategy;

import com.rag.rag.retrieve.FusionStrategy;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.RetrievalParams;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * ============================================================================
 * 融合策略工厂 RetrievalFusionStrategyFactory（P21 核心）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1) **注册中心**：按 {@link RetrievalFusionStrategy#name()} 收录所有 SPI 实现（别名归一，
 *      同名保留先注册者并 warn —— 与 P11 工具注册中心「先注册优先」语义一致）；
 *   2) **策略工厂**：按 Nacos 参数选定策略，把「池 + 两路 id 列表」投影成 SPI 输入模型，
 *      再把 {@link FusedChunk} 回填成 {@link HybridChunk}（正文从池里取，策略不接触正文）；
 *   3) **降级兜底**（门禁⑥）：未知策略名 / 灰度禁用 / 策略抛异常 → warn + 基线 RRF，
 *      **绝不外抛**，检索链路不中断；
 *   4) **签名提供**（门禁③）：实现 {@link FusionSignatureProvider}，缓存 key 追加策略签名。
 *
 * 与 P8 基线的关系：基线 {@link FusionStrategy}（rrf/weighted）保持原样，作为兜底实现传入；
 * 新 SPI 只在开关打开且参数合法时接管，因此「Nacos 回 rrf」或「关闭 SPI」即回到 P8 行为。
 * ============================================================================
 */
@Slf4j
public class RetrievalFusionStrategyFactory implements FusionSignatureProvider {

    private final Map<String, RetrievalFusionStrategy> registry;

    private final RetrievalFusionSettings settings;

    private final FusionMetrics metrics;

    /**
     * 构造注入。
     *
     * @param strategies SPI 实现列表（为空时全部走基线兜底）
     * @param settings   参数读取器
     * @param metrics    埋点（可为 null）
     */
    public RetrievalFusionStrategyFactory(List<RetrievalFusionStrategy> strategies,
                                          RetrievalFusionSettings settings,
                                          FusionMetrics metrics) {
        this.registry = new LinkedHashMap<>();
        this.settings = settings;
        this.metrics = metrics;
        if (strategies != null) {
            for (RetrievalFusionStrategy s : strategies) {
                if (s == null || s.name() == null || s.name().isBlank()) {
                    continue;
                }
                String key = RetrievalFusionSettings.canonical(s.name());
                RetrievalFusionStrategy old = registry.putIfAbsent(key, s);
                if (old != null) {
                    log.warn("[FusionStrategy] 策略名重复 {}，保留先注册实现 {}，忽略 {}", key,
                            old.getClass().getSimpleName(), s.getClass().getSimpleName());
                }
            }
        }
        log.info("[FusionStrategy] 策略注册完成 count={} names={} aliases={}",
                registry.size(), registry.keySet(), RetrievalFusionSettings.aliases());
    }

    /** 已注册策略名（升序）。 */
    public Set<String> available() {
        return new TreeSet<>(registry.keySet());
    }

    /** 当前灰度启用（且已注册）的策略名（升序）。 */
    public List<String> enabled() {
        FusionParam p = settings.current();
        List<String> out = new ArrayList<>();
        for (String name : available()) {
            if (p.enabled(name)) {
                out.add(name);
            }
        }
        return out;
    }

    /** 是否支持该策略（含别名）。 */
    public boolean supports(String name) {
        return name != null && registry.containsKey(RetrievalFusionSettings.canonical(name));
    }

    /** 当前参数快照。 */
    public FusionParam currentParam() {
        return settings.current();
    }

    @Override
    public String strategySignature() {
        return settings.current().signature();
    }

    @Override
    public String strategyName() {
        return settings.current().name();
    }

    /**
     * 执行融合（自动降级，绝不外抛）。
     *
     * @param pool       分片池（id -> HybridChunk）
     * @param vectorIds  向量路命中 id（按得分降序）
     * @param bm25Ids    BM25 路命中 id（按得分降序）
     * @param params     P8 检索参数（仅用于基线兜底）
     * @param baseline   基线融合实现（P8，兜底用）
     * @return 融合结果（chunks 非 null）
     */
    public FusionOutcome fuse(Map<String, HybridChunk> pool, List<String> vectorIds,
                              List<String> bm25Ids, RetrievalParams params, FusionStrategy baseline) {
        FusionParam param = settings.current();
        String requested = param.name();
        long t0 = System.nanoTime();
        RetrievalFusionStrategy strategy = registry.get(requested);
        String used = RrfFusionStrategy.NAME;
        boolean degraded = false;

        List<FusedChunk> fusedOut = null;
        if (strategy == null) {
            degraded = true;
            log.warn("[FusionStrategy] 策略 {} 不存在（可用={}），自动降级基线 RRF", requested, registry.keySet());
        } else if (!param.enabled(strategy.name())) {
            degraded = true;
            log.warn("[FusionStrategy] 策略 {} 已被灰度禁用（enabled-strategies={}），降级基线 RRF",
                    strategy.name(), param.enabledStrategies());
        } else {
            try {
                fusedOut = strategy.fusion(toVectorChunks(pool, vectorIds), toBm25Chunks(pool, bm25Ids), param);
                used = strategy.name();
            } catch (Throwable e) {
                degraded = true;
                log.warn("[FusionStrategy] 策略 {} 执行异常，自动降级基线 RRF: {}", strategy.name(), e.toString());
            }
        }

        List<HybridChunk> chunks;
        if (fusedOut == null) {
            chunks = baseline == null ? List.of() : baseline.fuse(pool, vectorIds, bm25Ids, params);
            used = RrfFusionStrategy.NAME;
        } else {
            chunks = toHybridChunks(pool, fusedOut);
        }

        long costMs = (System.nanoTime() - t0) / 1_000_000L;
        String label = degraded ? used + "(降级:" + requested + ")" : used;
        log.info("[FusionStrategy] 生效策略={} 参数={} 向量{}片 BM25{}片 融合{}片 耗时{}ms degraded={} signature={}",
                label, param.describe(), vectorIds == null ? 0 : vectorIds.size(),
                bm25Ids == null ? 0 : bm25Ids.size(), chunks.size(), costMs, degraded, param.signature());
        logScores(label, chunks);
        if (metrics != null) {
            // 降级路径 fusedOut 为 null：用基线结果回填原始分，保证 score 分布不丢样本（门禁④）
            metrics.onFusion(used, degraded, System.nanoTime() - t0,
                    fusedOut != null ? fusedOut : toFusedChunks(chunks));
        }
        return new FusionOutcome(chunks, label, degraded, param.signature());
    }

    /**
     * 逐分片打分日志（门禁④：原始分 + 融合分 + 排名 + 策略名，供检索质量分析）。
     * 分片数上限 60 行，防止异常大批量日志刷屏。
     */
    /** 基线结果 → 指标样本（保留原始分；融合分取 rrfScore，缺省用两路之和）。 */
    private static List<FusedChunk> toFusedChunks(List<HybridChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        List<FusedChunk> out = new ArrayList<>(chunks.size());
        for (HybridChunk c : chunks) {
            double fused = c.rrfScore() > 0 ? c.rrfScore() : c.vectorScore() + c.bm25Score();
            out.add(new FusedChunk(c.docId(), c.chunkIndex(), fused,
                    c.vectorScore(), c.bm25Score(), c.source()));
        }
        return out;
    }

    private void logScores(String strategy, List<HybridChunk> chunks) {
        int limit = Math.min(chunks.size(), 60);
        for (int i = 0; i < limit; i++) {
            HybridChunk c = chunks.get(i);
            log.info("[FusionStrategy] 策略={} 排名={} 分片={} 向量={} bm25={} 融合={} 源={}",
                    strategy, i + 1, c.id(), fmt(c.vectorScore()), fmt(c.bm25Score()),
                    fmt(c.rrfScore()), c.source());
        }
        if (chunks.size() > limit) {
            log.info("[FusionStrategy] 策略={} 其余 {} 个分片打分日志省略（上限 60 行）",
                    strategy, chunks.size() - limit);
        }
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.4f", v);
    }

    private static List<VectorChunk> toVectorChunks(Map<String, HybridChunk> pool, List<String> ids) {
        List<VectorChunk> out = new ArrayList<>(ids == null ? 0 : ids.size());
        if (ids == null || pool == null) {
            return out;
        }
        for (String id : ids) {
            HybridChunk c = pool.get(id);
            if (c != null) {
                out.add(new VectorChunk(c.docId(), c.chunkIndex(), c.vectorScore()));
            }
        }
        return out;
    }

    private static List<Bm25Chunk> toBm25Chunks(Map<String, HybridChunk> pool, List<String> ids) {
        List<Bm25Chunk> out = new ArrayList<>(ids == null ? 0 : ids.size());
        if (ids == null || pool == null) {
            return out;
        }
        for (String id : ids) {
            HybridChunk c = pool.get(id);
            if (c != null) {
                out.add(new Bm25Chunk(c.docId(), c.chunkIndex(), c.bm25Score()));
            }
        }
        return out;
    }

    /** 回填正文：按 (docId, chunkIndex) 从池取原 HybridChunk，仅替换融合得分。 */
    private static List<HybridChunk> toHybridChunks(Map<String, HybridChunk> pool, List<FusedChunk> fused) {
        List<HybridChunk> out = new ArrayList<>(fused.size());
        int missing = 0;
        for (FusedChunk f : fused) {
            HybridChunk base = pool == null ? null : pool.get(f.id());
            if (base == null) {
                missing++;
                continue;
            }
            out.add(new HybridChunk(base.docId(), base.chunkIndex(), base.title(), base.content(),
                    f.vectorScore(), f.bm25Score(), f.fusedScore(), f.source()));
        }
        if (missing > 0) {
            log.warn("[FusionStrategy] {} 个融合分片在池中缺失正文，已丢弃（策略不得凭空造分片）", missing);
        }
        return out;
    }
}
