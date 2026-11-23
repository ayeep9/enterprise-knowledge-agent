package com.rag.kb.retrieval.cache;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.experiment.ExperimentSignatureProvider;
import com.rag.rag.retrieve.strategy.FusionSignatureProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * ============================================================================
 * 检索缓存 Key 生成器 RetrievalCacheKeyGenerator（P20）
 * ----------------------------------------------------------------------------
 * key 结构（硬约束 2：跨空间、跨参数、跨权限不串缓存）：
 *
 *   {prefix}v1:{kbScope}:{paramSig}:{strategySig}:{queryHash}:{visibleHash}[:{experimentSig}]
 *
 *   - kbScope     ：知识库空间（单空间=kbId；多空间=multi-<sha8>；无可见文档=none）
 *   - paramSig    ：检索参数指纹（hybrid / 双路 topK / 融合策略与权重 / RRF k / 重排开关与模型）
 *   - strategySig ：P21 融合策略签名（策略名 + RRF k + 双路权重 + 归一化 + 灰度列表 sha256-12；
 *                   无策略提供者时固定 "base"，保证既有缓存 key 与 P20 断言不变）
 *
 * 为什么要单独一段 strategySig（门禁③）：paramSig 只看 P8 的 strategy/alpha/beta 文本，
 * 而 P21 的有效排序由「SPI 策略名 + 权重 + k + 归一化 + 灰度」共同决定；把签名独立成段后，
 * 改任一参数 → 签名变化 → 缓存自然 miss 回源；改回原参数 → 签名复现 → 命中原缓存，
 * 且不会误读旧策略留下的分片顺序。
 *   - queryHash   ：query 归一化（去首尾空白、连续空白折叠、小写）后的 sha256-16
 *   - visibleHash ：可见 doc_id 集合排序后 sha256-12
 *
 * 为什么 key 里必须带 visibleHash：本项目的权限过滤发生在「检索过程中」
 * （向量 filter 下推 + BM25 内存过滤），而不是检索后二次过滤，因此不同可见集
 * 若共用 key 会把 A 可见的片段返回给 B —— 这是权限泄漏，必须隔离。
 * 同一用户/同一权限快照的重复问句仍然命中；权限变化自然换 key。
 * ============================================================================
 */
@Component
public class RetrievalCacheKeyGenerator {

    /** key 版本段（结构变更时提升，老缓存自然失效）。 */
    public static final String KEY_VERSION = "v1";

    /** 空间标识：无可见文档。 */
    public static final String SCOPE_NONE = "none";

    /** 无策略提供者时使用的固定签名段（与 P20 key 结构等价，仅多一段常量）。 */
    public static final String SIGNATURE_BASE = "base";

    private final RetrievalCacheProperties properties;

    /** P21 融合策略签名提供者（可缺失：单测/未启用 SPI 的部署）。 */
    private final FusionSignatureProvider fusionSignatureProvider;

    /**
     * P22 实验分组签名提供者（可缺失：未启用 A/B 框架的部署）。
     * 非空时在 key 末尾追加第 9 段 experimentSig；为空时 key 与 P21 完全一致（8 段）。
     */
    private final ExperimentSignatureProvider experimentSignatureProvider;

    /**
     * 兼容构造器（P20 单测 `new RetrievalCacheKeyGenerator(properties)` 使用）。
     *
     * @param properties 缓存配置
     */
    public RetrievalCacheKeyGenerator(RetrievalCacheProperties properties) {
        this(properties, null, null);
    }

    /**
     * 兼容构造器（P21 单测 `new RetrievalCacheKeyGenerator(properties, fusionProvider)` 使用）。
     *
     * @param properties              缓存配置
     * @param fusionSignatureProvider 融合策略签名提供者
     */
    public RetrievalCacheKeyGenerator(RetrievalCacheProperties properties,
                                      FusionSignatureProvider fusionSignatureProvider) {
        this(properties, fusionSignatureProvider, null);
    }

    /**
     * 构造注入（Spring 主构造器，P22）。
     *
     * @param properties                缓存配置
     * @param fusionSignatureProvider   融合策略签名提供者（null=不区分策略，固定 base 段）
     * @param experimentSignatureProvider 实验分组签名提供者（null/空=不追加实验段）
     */
    @Autowired
    public RetrievalCacheKeyGenerator(RetrievalCacheProperties properties,
                                      FusionSignatureProvider fusionSignatureProvider,
                                      ExperimentSignatureProvider experimentSignatureProvider) {
        this.properties = properties;
        this.fusionSignatureProvider = fusionSignatureProvider;
        this.experimentSignatureProvider = experimentSignatureProvider;
    }

    /**
     * 生成缓存 key。
     *
     * @param kbScope       知识库空间标识（见 {@link #scopeOf(String, Collection)}）
     * @param query         用户问题
     * @param visibleDocIds 当前可见 doc_id 集合
     * @param params        检索参数快照
     * @return 完整 key
     */
    public String generate(String kbScope, String query, Set<Long> visibleDocIds, RetrievalParams params) {
        String key = properties.effectiveKeyPrefix() + KEY_VERSION + ":"
                + normalizeScope(kbScope) + ":"
                + paramSignature(params) + ":"
                + strategySignature() + ":"
                + queryHash(query) + ":"
                + visibleHash(visibleDocIds);
        // P22：仅在命中实验版本时追加第 9 段，基线/关闭实验保持 P21 的 8 段结构
        String experimentSig = experimentSignature();
        return experimentSig == null ? key : key + ":" + experimentSig;
    }

    /**
     * 当前融合策略签名（P21 门禁③）。
     *
     * 提供者缺失或抛异常时返回 {@link #SIGNATURE_BASE}：宁可少隔离也不能让 key 生成
     * 失败阻断检索（缓存是旁路，检索主链路优先）。
     *
     * @return sha256-12 或 "base"
     */
    public String strategySignature() {
        if (fusionSignatureProvider == null) {
            return SIGNATURE_BASE;
        }
        try {
            String sig = fusionSignatureProvider.strategySignature();
            return sig == null || sig.isBlank() ? SIGNATURE_BASE : sig;
        } catch (Exception e) {
            return SIGNATURE_BASE;
        }
    }

    /**
     * 当前实验分组签名（P22 门禁③）。
     *
     * 与 strategySignature 的区别：实验未命中时返回 null（而不是 "base"），
     * 这样基线缓存 key 的段数与 P21 完全一致，既有缓存继续命中、旧单测不破。
     *
     * @return sha256-12 或 null（基线）
     */
    public String experimentSignature() {
        if (experimentSignatureProvider == null) {
            return null;
        }
        try {
            String sig = experimentSignatureProvider.experimentSignature();
            return sig == null || sig.isBlank() ? null : sig;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 空间标识计算：单空间=kbId；多空间=multi-<sha8>；空集合=none。
     *
     * @param kbId  单空间时已知的 kbId（可为 null）
     * @param kbIds 可见文档所属空间集合
     * @return 空间标识
     */
    public String scopeOf(String kbId, Collection<String> kbIds) {
        List<String> cleaned = new ArrayList<>();
        if (kbIds != null) {
            for (String k : kbIds) {
                if (k != null && !k.isBlank()) {
                    String v = k.trim();
                    if (!cleaned.contains(v)) {
                        cleaned.add(v);
                    }
                }
            }
        }
        if (cleaned.isEmpty()) {
            return kbId == null || kbId.isBlank() ? SCOPE_NONE : kbId.trim();
        }
        if (cleaned.size() == 1) {
            return cleaned.get(0);
        }
        cleaned.sort(String::compareTo);
        return "multi-" + sha(String.join(",", cleaned), 8);
    }

    /**
     * 检索参数指纹（门禁①：topN / RRF 权重改动 → key 变化）。
     *
     * @param params 参数快照（null 视为空指纹）
     * @return sha256-12
     */
    public String paramSignature(RetrievalParams params) {
        if (params == null) {
            return sha("null", 12);
        }
        String canonical = "h" + params.hybridEnabled()
                + "|v" + params.vectorTopK()
                + "|b" + params.bm25TopK()
                + "|f" + params.fusionStrategy()
                + "|k" + params.rrfK()
                + "|a" + params.alpha()
                + "|e" + params.beta()
                + "|r" + params.rerankEnabled()
                + "|m" + params.rerankModel()
                + "|n" + params.rerankTopN()
                + "|c" + params.rerankMaxCandidates();
        return sha(canonical, 12);
    }

    /**
     * query 归一化哈希（去首尾空白、连续空白折叠、小写）。
     *
     * @param query 原始问题
     * @return sha256-16
     */
    public String queryHash(String query) {
        String q = query == null ? "" : query.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return sha(q, 16);
    }

    /**
     * 可见集哈希（排序后拼接，集合顺序无关）。
     *
     * @param visibleDocIds 可见 doc_id 集合
     * @return sha256-12
     */
    public String visibleHash(Set<Long> visibleDocIds) {
        if (visibleDocIds == null || visibleDocIds.isEmpty()) {
            return sha("empty", 12);
        }
        List<Long> ids = new ArrayList<>(visibleDocIds);
        ids.sort(Long::compareTo);
        StringBuilder sb = new StringBuilder(ids.size() * 8);
        for (Long id : ids) {
            sb.append(id).append(',');
        }
        return sha(sb.toString(), 12);
    }

    /**
     * 是否属于某空间前缀（空间级失效用）。
     *
     * @param key   缓存 key
     * @param scope 空间标识
     * @return true=属于该空间
     */
    public boolean belongsToScope(String key, String scope) {
        if (key == null || scope == null || scope.isBlank()) {
            return false;
        }
        return key.startsWith(properties.effectiveKeyPrefix() + KEY_VERSION + ":" + normalizeScope(scope) + ":");
    }

    /**
     * 空间级前缀（SCAN MATCH 用）。
     *
     * @param scope 空间标识
     * @return 前缀
     */
    public String scopePrefix(String scope) {
        return properties.effectiveKeyPrefix() + KEY_VERSION + ":" + normalizeScope(scope) + ":";
    }

    /** 空/null 空间标识归一。 */
    private String normalizeScope(String scope) {
        return scope == null || scope.isBlank() ? SCOPE_NONE : scope.trim();
    }

    /** sha256 截断十六进制。 */
    static String sha(String raw, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((raw == null ? "" : raw).getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            return hex.length() <= len ? hex : hex.substring(0, len);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}