package com.rag.rag.retrieve.experiment;

import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.strategy.FusionParam;
import com.rag.rag.retrieve.strategy.RetrievalFusionSettings;

import java.util.Locale;

/**
 * ============================================================================
 * 实验上下文 ExperimentContext（P22 核心，ThreadLocal）
 * ----------------------------------------------------------------------------
 * 为什么用 ThreadLocal：实验路由必须对「一次检索请求」全程可见 ——
 *   RetrievalSettings.current()（读 topK/重排开关）、RetrievalFusionSettings.current()
 *   （读融合策略/权重）、RetrievalCacheKeyGenerator（写 experimentSig）、
 *   RetrievalCacheDecorator（命中/未命中指标）分散在 4 个类里。若逐层传参，
 *   需要改 HybridRetriever / 装饰器 / 策略签名等既有方法签名（违反「不侵入检索链」）。
 *
 * 写入点唯一：ExperimentAspect 在 HybridRetriever.retrieve 外层 resolve 后 set，
 * finally clear（防止线程池复用串号）。
 *
 * 覆盖只做「该实验显式配置的字段」：
 *   - applyToParams：topK / 重排开关 / 基线融合策略名（仅 rrf|weighted 对 P8 字段合法）；
 *   - applyToFusion：SPI 策略名 / rrfK / 双路权重 / 归一化。
 * 基线路由或 group=null 时原样返回同一实例（零拷贝、零开销）。
 * ============================================================================
 */
public final class ExperimentContext {

    private static final ThreadLocal<ExperimentRoute> HOLDER = new ThreadLocal<>();

    private ExperimentContext() {
    }

    /** 当前线程路由（未设置=null，表示基线/框架关闭）。 */
    public static ExperimentRoute current() {
        return HOLDER.get();
    }

    /** 设置当前线程路由（null 等价 clear）。 */
    public static void set(ExperimentRoute route) {
        if (route == null) {
            HOLDER.remove();
        } else {
            HOLDER.set(route);
        }
    }

    /** 清理（切面 finally 必须调用）。 */
    public static void clear() {
        HOLDER.remove();
    }

    /**
     * 应用实验分组对 P8 检索参数的覆盖。
     *
     * @param base 基线参数快照（可为 null）
     * @return 覆盖后的新快照；无覆盖时返回 base 本身
     */
    public static RetrievalParams applyToParams(RetrievalParams base) {
        if (base == null) {
            return null;
        }
        ExperimentRoute route = HOLDER.get();
        if (route == null || route.baseline() || route.group() == null) {
            return base;
        }
        ExperimentGroup g = route.group();
        int vectorTopK = g.getVectorTopK() == null ? base.vectorTopK() : clamp(g.getVectorTopK(), 1, 100);
        int bm25TopK = g.getBm25TopK() == null ? base.bm25TopK() : clamp(g.getBm25TopK(), 1, 100);
        boolean rerank = g.getRerankEnabled() == null ? base.rerankEnabled() : g.getRerankEnabled();
        String strategy = base.fusionStrategy();
        if (g.getFusionStrategy() != null && isBaselineStrategy(g.getFusionStrategy())) {
            strategy = g.getFusionStrategy().trim().toLowerCase(Locale.ROOT);
        }
        int rrfK = g.getRrfK() == null ? base.rrfK() : clamp(g.getRrfK(), 1, 1000);
        return new RetrievalParams(base.hybridEnabled(), vectorTopK, bm25TopK, strategy, rrfK,
                base.alpha(), base.beta(), rerank, base.rerankModel(), base.rerankTopN(),
                base.rerankMaxCandidates(), base.breakerThreshold(), base.breakerCooldownSeconds(),
                base.fallbackVectorOnly(), base.reranker());
    }

    /**
     * 应用实验分组对 SPI 融合参数的覆盖。
     *
     * @param base 基线融合参数（可为 null）
     * @return 覆盖后的新快照；无覆盖时返回 base 本身
     */
    public static FusionParam applyToFusion(FusionParam base) {
        if (base == null) {
            return null;
        }
        ExperimentRoute route = HOLDER.get();
        if (route == null || route.baseline() || route.group() == null) {
            return base;
        }
        ExperimentGroup g = route.group();
        String name = g.getFusionStrategy() == null || g.getFusionStrategy().isBlank()
                ? base.name() : RetrievalFusionSettings.canonical(g.getFusionStrategy());
        int rrfK = g.getRrfK() == null ? base.rrfK() : clamp(g.getRrfK(), 1, 1000);
        double vw = g.getVectorWeight() == null ? base.vectorWeight() : clamp(g.getVectorWeight(), 0.0d, 10.0d);
        double bw = g.getBm25Weight() == null ? base.bm25Weight() : clamp(g.getBm25Weight(), 0.0d, 10.0d);
        boolean normalize = g.getNormalize() == null ? base.normalize() : g.getNormalize();
        return new FusionParam(name, rrfK, vw, bw, normalize, base.enabledStrategies());
    }

    /** P8 基线融合策略名（只有这两个写回 RetrievalParams 是合法的）。 */
    private static boolean isBaselineStrategy(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return "rrf".equals(s) || "weighted".equals(s);
    }

    private static int clamp(int v, int min, int max) {
        return Math.min(max, Math.max(min, v));
    }

    private static double clamp(double v, double min, double max) {
        return Math.min(max, Math.max(min, v));
    }
}
