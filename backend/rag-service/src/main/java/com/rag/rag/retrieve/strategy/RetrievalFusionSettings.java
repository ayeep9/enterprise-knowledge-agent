package com.rag.rag.retrieve.strategy;

import com.rag.rag.retrieve.experiment.ExperimentContext;
import com.rag.rag.retrieve.strategy.config.RetrievalFusionProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * ============================================================================
 * 融合参数读取器 RetrievalFusionSettings（P21 热刷新核心）
 * ----------------------------------------------------------------------------
 * 设计要点（与 P8 RetrievalSettings 的差异，务必理解）：
 *   - **不用 @ConfigurationProperties + @RefreshScope 快照**，而是每次检索现读
 *     {@link Environment}：Nacos 配置变更 → Environment 立即更新 → 下一次检索即生效，
 *     不依赖 Bean 重建，也不受「@RefreshScope 懒重建需先触发一次调用」的影响；
 *   - 参数非法（未知策略名、非数字、越界）**不抛异常**：逐项回退默认值并 warn，
 *     由 {@code RetrievalFusionStrategyFactory} 再判断策略是否可用并降级基线 RRF；
 *   - 键兼容三种写法（门禁用 `fusion.strategy.name`，yml 默认用 `fusion.name`，
 *     历史标量 `fusion.strategy`），优先级从高到低。
 * ============================================================================
 */
@Slf4j
public class RetrievalFusionSettings {

    /** 策略名键（门禁/推荐写法，Nacos 下发）。 */
    public static final String KEY_NAME = "rag.retrieval.fusion.strategy.name";

    /** 策略名键（yml 默认写法）。 */
    public static final String KEY_NAME_SIMPLE = "rag.retrieval.fusion.name";

    /** 策略名键（P8 历史标量，兼容）。 */
    public static final String KEY_NAME_LEGACY = "rag.retrieval.fusion.strategy";

    /** RRF k 键。 */
    public static final String KEY_RRF_K = "rag.retrieval.fusion.rrf-k";

    /** RRF k 键（P8 历史）。 */
    public static final String KEY_RRF_K_LEGACY = "rag.retrieval.rrf-k";

    /** 向量权重键。 */
    public static final String KEY_VECTOR_WEIGHT = "rag.retrieval.fusion.vector-weight";

    /** 向量权重键（P8 历史 alpha）。 */
    public static final String KEY_VECTOR_WEIGHT_LEGACY = "rag.retrieval.fusion.alpha";

    /** BM25 权重键。 */
    public static final String KEY_BM25_WEIGHT = "rag.retrieval.fusion.bm25-weight";

    /** BM25 权重键（P8 历史 beta）。 */
    public static final String KEY_BM25_WEIGHT_LEGACY = "rag.retrieval.fusion.beta";

    /** 归一化开关键。 */
    public static final String KEY_NORMALIZE = "rag.retrieval.fusion.normalize";

    /** 灰度启用列表键（逗号分隔）。 */
    public static final String KEY_ENABLED = "rag.retrieval.fusion.enabled-strategies";

    /** 默认策略名。 */
    public static final String DEFAULT_NAME = RrfFusionStrategy.NAME;

    /** 默认 RRF k（与 P8 基线一致）。 */
    public static final int DEFAULT_RRF_K = 60;

    /** 默认双路权重（与 P8 基线 alpha/beta 一致）。 */
    public static final double DEFAULT_WEIGHT = 0.5d;

    /** 默认归一化开关。 */
    public static final boolean DEFAULT_NORMALIZE = true;

    /** 别名表：输入 → 规范名。 */
    private static final List<String[]> ALIASES = List.of(
            new String[]{"rrf", RrfFusionStrategy.NAME},
            new String[]{"reciprocal-rank", RrfFusionStrategy.NAME},
            new String[]{"reciprocal-rank-fusion", RrfFusionStrategy.NAME},
            new String[]{"weighted", LinearWeightFusionStrategy.NAME},
            new String[]{"linear", LinearWeightFusionStrategy.NAME},
            new String[]{"linearweight", LinearWeightFusionStrategy.NAME},
            new String[]{"linear-weight", LinearWeightFusionStrategy.NAME},
            new String[]{"raw", RawScoreFusionStrategy.NAME},
            new String[]{"raw-score", RawScoreFusionStrategy.NAME},
            new String[]{"rawscore", RawScoreFusionStrategy.NAME});

    private final Environment environment;

    private final RetrievalFusionProperties properties;

    /**
     * 构造注入。
     *
     * @param environment Spring Environment（Nacos 属性源已合并）
     * @param properties  默认值兜底（yml / @ConfigurationProperties）
     */
    public RetrievalFusionSettings(Environment environment, RetrievalFusionProperties properties) {
        this.environment = environment;
        this.properties = properties;
    }

    /**
     * 读取当前参数快照（每次检索调用一次，开销为若干次 getProperty）。
     *
     * @return 参数快照（绝不为 null）
     */
    public FusionParam current() {
        String rawName = firstNonBlank(KEY_NAME, KEY_NAME_SIMPLE, KEY_NAME_LEGACY);
        String name = rawName == null ? defaultName() : canonical(rawName);
        int rrfK = clampInt(firstNonBlank(KEY_RRF_K, KEY_RRF_K_LEGACY), defaultRrfK(), 1, 1000, KEY_RRF_K);
        double vw = clampDouble(firstNonBlank(KEY_VECTOR_WEIGHT, KEY_VECTOR_WEIGHT_LEGACY),
                defaultVectorWeight(), 0.0d, 10.0d, KEY_VECTOR_WEIGHT);
        double bw = clampDouble(firstNonBlank(KEY_BM25_WEIGHT, KEY_BM25_WEIGHT_LEGACY),
                defaultBm25Weight(), 0.0d, 10.0d, KEY_BM25_WEIGHT);
        boolean normalize = readBoolean(KEY_NORMALIZE, defaultNormalize());
        List<String> enabled = readList(KEY_ENABLED);
        // P22：命中实验组时按组配置覆盖策略名/权重/k/归一化（基线时原样返回）
        return ExperimentContext.applyToFusion(new FusionParam(name, rrfK, vw, bw, normalize, enabled));
    }

    /**
     * 别名归一：已知别名映射为规范名；未知值原样返回（由工厂判定为非法并降级）。
     *
     * @param raw 原始配置值
     * @return 规范名或原值（小写连字符）
     */
    public static String canonical(String raw) {
        String norm = FusionParam.norm(raw);
        for (String[] alias : ALIASES) {
            if (alias[0].equals(norm)) {
                return alias[1];
            }
        }
        return norm;
    }

    /** 全部已知别名（状态接口展示）。 */
    public static List<String> aliases() {
        List<String> out = new ArrayList<>(ALIASES.size());
        for (String[] a : ALIASES) {
            out.add(a[0] + "->" + a[1]);
        }
        return out;
    }

    private String firstNonBlank(String... keys) {
        for (String key : keys) {
            String v = environment == null ? null : environment.getProperty(key);
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private List<String> readList(String key) {
        String raw = environment == null ? null : environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return properties == null || properties.getEnabledStrategies() == null
                    ? List.of() : List.copyOf(properties.getEnabledStrategies());
        }
        List<String> out = new ArrayList<>();
        for (String part : Arrays.asList(raw.split(","))) {
            if (!part.isBlank()) {
                out.add(canonical(part));
            }
        }
        return out;
    }

    private boolean readBoolean(String key, boolean def) {
        String raw = environment == null ? null : environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return def;
        }
        return "true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim())
                || "yes".equalsIgnoreCase(raw.trim());
    }

    private int clampInt(String raw, int def, int min, int max, String key) {
        if (raw == null) {
            return def;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            if (v < min || v > max) {
                log.warn("[FusionStrategy] 配置 {}={} 越界，按 [{},{}] 截断", key, v, min, max);
                return Math.max(min, Math.min(max, v));
            }
            return v;
        } catch (NumberFormatException e) {
            log.warn("[FusionStrategy] 配置 {}={} 非整数，回退默认 {}", key, raw, def);
            return def;
        }
    }

    private double clampDouble(String raw, double def, double min, double max, String key) {
        if (raw == null) {
            return def;
        }
        try {
            double v = Double.parseDouble(raw.trim());
            if (Double.isNaN(v) || v < min || v > max) {
                log.warn("[FusionStrategy] 配置 {}={} 越界，按 [{},{}] 截断", key, v, min, max);
                return Double.isNaN(v) ? def : Math.max(min, Math.min(max, v));
            }
            return v;
        } catch (NumberFormatException e) {
            log.warn("[FusionStrategy] 配置 {}={} 非数字，回退默认 {}", key, raw, def);
            return def;
        }
    }

    private String defaultName() {
        return properties == null || properties.getName() == null || properties.getName().isBlank()
                ? DEFAULT_NAME : canonical(properties.getName());
    }

    private int defaultRrfK() {
        return properties == null ? DEFAULT_RRF_K : properties.getRrfK();
    }

    private double defaultVectorWeight() {
        return properties == null ? DEFAULT_WEIGHT : properties.getVectorWeight();
    }

    private double defaultBm25Weight() {
        return properties == null ? DEFAULT_WEIGHT : properties.getBm25Weight();
    }

    private boolean defaultNormalize() {
        return properties == null ? DEFAULT_NORMALIZE : properties.isNormalize();
    }
}
