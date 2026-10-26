package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;

/**
 * ============================================================================
 * 检索链路生效参数快照 RetrievalParams（P8 新增）
 * ----------------------------------------------------------------------------
 * 职责：
 *   把 rag.retrieval.* 下所有可调参数（混合开关、双路 topK、融合策略与权重、
 *   重排开关与模型、熔断阈值、降级开关）收敛为一个**不可变快照**，
 *   供 HybridRetriever / 融合策略 / 重排器在每个请求内一次性读取。
 *
 * 为什么要快照：
 *   - 一次检索流程必须用「同一套参数」跑完（双路召回、融合、重排不能各读各的，
 *     否则热刷新瞬间可能出现召回 20 片、重排按 5 片截断的口径错位）；
 *   - 快照不可变 → 天然线程安全，配置刷新只替换引用，读请求无锁。
 *
 * 取值优先级（P8）：
 *   Environment（Nacos / 环境变量 / yml）> RetrievalProperties 默认值。
 *   之所以先读 Environment 再回退到绑定对象：Nacos 刷新后 Environment 立即更新，
 *   而 @ConfigurationProperties Bean 的重绑定依赖 ConfigurationPropertiesRebinder，
 *   双通道取值可避免「刷新事件时序不同步」导致个别字段取到旧值。
 *
 * 演示代码（Demo）：合法值域做保守收敛（topK 1~100、topN 1~50、权重 >=0），
 *   非法配置只告警不改行为；生产推荐写法（Prod）：配置中心侧做 schema 校验，
 *   非法值直接拒绝发布（fail-fast），并在发布流水线里跑冒烟检索。
 * ============================================================================
 *
 * @param hybridEnabled          混合检索总开关（false = 纯向量，回落 P7 基线）
 * @param vectorTopK             向量路召回条数
 * @param bm25TopK               BM25 路召回条数
 * @param fusionStrategy         融合策略：rrf | weighted
 * @param rrfK                   RRF 常数（默认 60）
 * @param alpha                  加权融合向量权重
 * @param beta                   加权融合 BM25 权重
 * @param rerankEnabled          重排开关（false = 融合结果直接截断）
 * @param rerankModel            重排器实现名：bge-m3 | demo | llm
 * @param rerankTopN             重排后进入 prompt 的片段数
 * @param rerankMaxCandidates    送入重排的候选上限（控制 embedding 调用量/延迟）
 * @param breakerThreshold       熔断阈值：连续失败次数
 * @param breakerCooldownSeconds 熔断冷却秒数
 * @param fallbackVectorOnly     是否允许整体降级为纯向量（组件异常时的兜底开关）
 * @param reranker               兼容旧字段 rag.retrieval.reranker（demo|llm）
 */
@Slf4j
public record RetrievalParams(boolean hybridEnabled,
                              int vectorTopK,
                              int bm25TopK,
                              String fusionStrategy,
                              int rrfK,
                              double alpha,
                              double beta,
                              boolean rerankEnabled,
                              String rerankModel,
                              int rerankTopN,
                              int rerankMaxCandidates,
                              int breakerThreshold,
                              int breakerCooldownSeconds,
                              boolean fallbackVectorOnly,
                              String reranker) {

    /** 混合检索总开关配置键 */
    public static final String KEY_HYBRID_ENABLED = "rag.retrieval.hybrid.enabled";
    /** 向量召回 topK 配置键 */
    public static final String KEY_VECTOR_TOP_K = "rag.retrieval.vector.top-k";
    /** BM25 召回 topK 配置键 */
    public static final String KEY_BM25_TOP_K = "rag.retrieval.bm25.top-k";
    /** 融合策略配置键 */
    public static final String KEY_FUSION_STRATEGY = "rag.retrieval.fusion.strategy";
    /** 融合向量权重配置键 */
    public static final String KEY_FUSION_ALPHA = "rag.retrieval.fusion.alpha";
    /** 融合 BM25 权重配置键 */
    public static final String KEY_FUSION_BETA = "rag.retrieval.fusion.beta";
    /** RRF 常数配置键 */
    public static final String KEY_RRF_K = "rag.retrieval.rrf-k";
    /** 重排开关配置键 */
    public static final String KEY_RERANK_ENABLED = "rag.retrieval.rerank.enabled";
    /** 重排模型配置键 */
    public static final String KEY_RERANK_MODEL = "rag.retrieval.rerank.model";
    /** 重排后截取条数配置键 */
    public static final String KEY_RERANK_TOP_N = "rag.retrieval.rerank.top-n";
    /** 送重排候选上限配置键 */
    public static final String KEY_RERANK_MAX_CANDIDATES = "rag.retrieval.rerank.max-candidates";
    /** 熔断阈值配置键 */
    public static final String KEY_BREAKER_THRESHOLD = "rag.retrieval.rerank.breaker-threshold";
    /** 熔断冷却配置键 */
    public static final String KEY_BREAKER_COOLDOWN = "rag.retrieval.rerank.breaker-cooldown-seconds";
    /** 降级为纯向量开关配置键 */
    public static final String KEY_FALLBACK_VECTOR_ONLY = "rag.retrieval.fallback.vector-only";
    /** 兼容旧重排器名配置键 */
    public static final String KEY_RERANKER = "rag.retrieval.reranker";

    /** 合法融合策略集合 */
    private static final java.util.Set<String> STRATEGIES = java.util.Set.of("rrf", "weighted");

    /**
     * 从 Environment（优先）+ RetrievalProperties（兜底）构建快照。
     *
     * @param env    Spring Environment，可为 null（单测/非 Spring 场景）
     * @param props  配置绑定对象，可为 null
     * @return 生效参数快照（字段已做合法值收敛）
     */
    public static RetrievalParams from(Environment env, RetrievalProperties props) {
        RetrievalProperties def = props == null ? new RetrievalProperties() : props;
        RetrievalProperties.Hybrid hybrid = def.getHybrid();
        RetrievalProperties.Vector vector = def.getVector();
        RetrievalProperties.Bm25 bm25 = def.getBm25();
        RetrievalProperties.Fusion fusion = def.getFusion();
        RetrievalProperties.Rerank rerank = def.getRerank();
        RetrievalProperties.Fallback fallback = def.getFallback();

        boolean hybridEnabled = bool(env, KEY_HYBRID_ENABLED, hybrid.isEnabled());
        int vectorTopK = clamp(intOf(env, KEY_VECTOR_TOP_K, vector.getTopK() > 0 ? vector.getTopK() : def.getVectorTopK()), 1, 100);
        int bm25TopK = clamp(intOf(env, KEY_BM25_TOP_K, bm25.getTopK() > 0 ? bm25.getTopK() : def.getBm25TopK()), 1, 100);
        String strategy = normalizeStrategy(str(env, KEY_FUSION_STRATEGY, fusion.getStrategy()));
        int rrfK = clamp(intOf(env, KEY_RRF_K, def.getRrfK()), 1, 1000);
        double alpha = Math.max(0, dblOf(env, KEY_FUSION_ALPHA, fusion.getAlpha()));
        double beta = Math.max(0, dblOf(env, KEY_FUSION_BETA, fusion.getBeta()));
        boolean rerankEnabled = bool(env, KEY_RERANK_ENABLED, rerank.isEnabled());
        String model = str(env, KEY_RERANK_MODEL, rerank.getModel());
        int topN = clamp(intOf(env, KEY_RERANK_TOP_N, rerank.getTopN() > 0 ? rerank.getTopN() : def.getRerankTopN()), 1, 50);
        int maxCand = clamp(intOf(env, KEY_RERANK_MAX_CANDIDATES, rerank.getMaxCandidates()), 1, 100);
        int threshold = clamp(intOf(env, KEY_BREAKER_THRESHOLD, rerank.getBreakerThreshold()), 1, 100);
        int cooldown = clamp(intOf(env, KEY_BREAKER_COOLDOWN, rerank.getBreakerCooldownSeconds()), 1, 3600);
        boolean fallbackVector = bool(env, KEY_FALLBACK_VECTOR_ONLY, fallback.isVectorOnly());
        String reranker = str(env, KEY_RERANKER, def.getReranker());
        return new RetrievalParams(hybridEnabled, vectorTopK, bm25TopK, strategy, rrfK, alpha, beta,
                rerankEnabled, model, topN, maxCand, threshold, cooldown, fallbackVector, reranker);
    }

    /**
     * 融合策略归一化：未知值告警并回退 rrf。
     *
     * @param raw 原始配置值
     * @return rrf | weighted
     */
    private static String normalizeStrategy(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase();
        if (STRATEGIES.contains(v)) {
            return v;
        }
        log.warn("[RetrievalParams] 未知 fusion.strategy='{}'，回退 rrf", raw);
        return "rrf";
    }

    /**
     * 可读描述（用于启动/热刷新日志与运维脚本 status）。
     *
     * @return 单行描述
     */
    public String describe() {
        return "hybrid=" + hybridEnabled
                + ", vectorTopK=" + vectorTopK
                + ", bm25TopK=" + bm25TopK
                + ", fusion=" + fusionStrategy + "(k=" + rrfK + ",alpha=" + alpha + ",beta=" + beta + ")"
                + ", rerank=" + rerankEnabled + "(" + rerankModel + ",topN=" + rerankTopN + ",maxCand=" + rerankMaxCandidates + ")"
                + ", breaker=" + breakerThreshold + "/" + breakerCooldownSeconds + "s"
                + ", fallbackVectorOnly=" + fallbackVectorOnly;
    }

    private static String str(Environment env, String key, String dft) {
        if (env == null) {
            return dft;
        }
        String v = env.getProperty(key);
        return v == null || v.isBlank() ? dft : v.trim();
    }

    private static boolean bool(Environment env, String key, boolean dft) {
        String v = str(env, key, null);
        if (v == null) {
            return dft;
        }
        String s = v.toLowerCase();
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s) || "on".equals(s)) {
            return true;
        }
        if ("false".equals(s) || "0".equals(s) || "no".equals(s) || "off".equals(s)) {
            return false;
        }
        log.warn("[RetrievalParams] 布尔配置 {}={} 非法，回退默认 {}", key, v, dft);
        return dft;
    }

    private static int intOf(Environment env, String key, int dft) {
        String v = str(env, key, null);
        if (v == null) {
            return dft;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            log.warn("[RetrievalParams] 整数配置 {}={} 非法，回退默认 {}", key, v, dft);
            return dft;
        }
    }

    private static double dblOf(Environment env, String key, double dft) {
        String v = str(env, key, null);
        if (v == null) {
            return dft;
        }
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            log.warn("[RetrievalParams] 浮点配置 {}={} 非法，回退默认 {}", key, v, dft);
            return dft;
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.min(max, Math.max(min, v));
    }
}
