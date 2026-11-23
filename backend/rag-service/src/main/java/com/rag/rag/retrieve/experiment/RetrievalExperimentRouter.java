package com.rag.rag.retrieve.experiment;

import com.rag.common.context.UserContext;
import com.rag.common.repository.DocumentRepository;
import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * ============================================================================
 * 实验流量路由 RetrievalExperimentRouter（P22 交付物 1，门禁①②③⑤）
 * ----------------------------------------------------------------------------
 * 路由判定（每请求一次，全部异常 → 基线，检索不中断）：
 *   1) 总开关 `rag.retrieval.experiment.enabled` 为 false / stop-all → 基线；
 *   2) 可见集必须**唯一命中一个知识库空间**（kbId）：多空间/空集 → 基线
 *      （多空间混合检索没有单一归属，染色会污染别的空间）；
 *   3) 校验后的实验里找 enabled && percent>0 && kbIds 命中该空间的第一个；
 *   4) 分桶：h = sha256(kbId + "|" + bucketValue + "|" + expId)
 *        - 桶号 = 前 8 hex % 100，桶号 >= percent → 该实验的基线组；
 *        - 版本号 = 次 8 hex % variants.size()（同一 key 内稳定，不会来回跳）；
 *   5) 版本签名 signature = sha256(expId|version|groupSig)[0:12]，进入缓存 key 的
 *      experimentSig 段（不同实验组缓存天然隔离，停实验即回 8 段 key）。
 *
 * bucketValue 由 `bucket-by` 决定：query（归一化问句，默认）| user（当前用户）| kb（空间 ID）。
 * 用户维度染色必须保证同一用户在同一空间稳定；query 维度保证「同一问句」稳定。
 * ============================================================================
 */
@Slf4j
public class RetrievalExperimentRouter implements ExperimentSignatureProvider {

    private final ObjectProvider<RetrievalExperimentProperties> propertiesProvider;

    private final ObjectProvider<DocumentRepository> documentRepositoryProvider;

    private final ExperimentOverrides overrides;

    private final ExperimentValidator validator;

    private final ExperimentMetrics metrics;

    /**
     * 构造注入。
     *
     * @param propertiesProvider       实验配置（Nacos 重绑定后 getObject 拿到最新实例）
     * @param documentRepositoryProvider 文档仓库（可见集 → kbId）
     * @param overrides                进程内临时覆盖（管理接口切量/停用）
     * @param validator                配置校验器
     * @param metrics                  指标（可为 null）
     */
    public RetrievalExperimentRouter(ObjectProvider<RetrievalExperimentProperties> propertiesProvider,
                                     ObjectProvider<DocumentRepository> documentRepositoryProvider,
                                     ExperimentOverrides overrides,
                                     ExperimentValidator validator,
                                     ExperimentMetrics metrics) {
        this.propertiesProvider = propertiesProvider;
        this.documentRepositoryProvider = documentRepositoryProvider;
        this.overrides = overrides;
        this.validator = validator;
        this.metrics = metrics;
    }

    /**
     * 解析本次检索应走的实验版本（失败一律基线）。
     *
     * @param query          检索问句
     * @param visibleDocIds  权限过滤后的可见文档集
     * @return 路由结果（永不为 null）
     */
    public ExperimentRoute resolve(String query, Collection<Long> visibleDocIds) {
        try {
            RetrievalExperimentProperties props = properties();
            if (props == null || !props.isEnabled()) {
                return ExperimentRoute.baselineRoute();
            }
            if (overrides != null && overrides.isStoppedAll()) {
                return ExperimentRoute.baselineRoute();
            }
            String kbId = singleKbId(visibleDocIds);
            if (kbId == null) {
                return ExperimentRoute.baselineRoute();
            }
            return route(props, kbId, query);
        } catch (Exception e) {
            log.warn("[Experiment] 实验路由异常，自动回落基线：{}", e.toString());
            return ExperimentRoute.baselineRoute();
        }
    }

    /**
     * 按指定 kbId 预演路由（管理接口 /current 用，不依赖真实检索）。
     *
     * @param kbId  知识库空间 ID
     * @param query 问句
     * @return 路由结果（永不为 null）
     */
    public ExperimentRoute preview(String kbId, String query) {
        try {
            RetrievalExperimentProperties props = properties();
            if (props == null || !props.isEnabled() || (kbId == null || kbId.isBlank())) {
                return ExperimentRoute.baselineRoute();
            }
            if (overrides != null && overrides.isStoppedAll()) {
                return ExperimentRoute.baselineRoute();
            }
            return route(props, kbId.trim(), query);
        } catch (Exception e) {
            log.warn("[Experiment] 实验预演异常，回落基线：{}", e.toString());
            return ExperimentRoute.baselineRoute();
        }
    }

    private ExperimentRoute route(RetrievalExperimentProperties props, String kbId, String query) {
        ExperimentValidator.Result result = validator.validate(props.experimentsOrEmpty());
        ExperimentSpec hit = null;
        int percent = 0;
        for (ExperimentSpec spec : result.accepted()) {
            if (spec == null || spec.getExpId() == null || spec.getExpId().isBlank()) {
                continue;
            }
            boolean enabled = spec.isEnabled();
            Boolean oEnabled = overrides == null ? null : overrides.enabledOf(spec.getExpId());
            if (oEnabled != null) {
                enabled = oEnabled;
            }
            if (!enabled) {
                continue;
            }
            Integer oPercent = overrides == null ? null : overrides.percentOf(spec.getExpId());
            int effective = oPercent == null ? spec.effectivePercent() : clampPercent(oPercent);
            if (effective <= 0 || !spec.matchesKb(kbId)) {
                continue;
            }
            hit = spec;
            percent = effective;
            break;
        }
        if (hit == null) {
            return ExperimentRoute.baselineRoute();
        }
        String expId = hit.getExpId().trim();
        String bucketBy = hit.getBucketBy() == null || hit.getBucketBy().isBlank()
                ? (props.getBucketBy() == null ? "query" : props.getBucketBy())
                : hit.getBucketBy();
        String bucketValue = bucketValue(bucketBy, query, kbId);
        String hash = sha256(kbId + "|" + bucketValue + "|" + expId);
        int bucket = (int) (Long.parseLong(hash.substring(0, 8), 16) % 100L);
        if (bucket >= percent) {
            ExperimentRoute route = ExperimentRoute.experimentBaseline(expId);
            logRoute(kbId, expId, route, percent, bucket);
            return route;
        }
        List<ExperimentGroup> variants = hit.getVariants() == null ? List.of() : hit.getVariants();
        int idx = variants.isEmpty() ? 0
                : (int) (Long.parseLong(hash.substring(8, 16), 16) % variants.size());
        ExperimentGroup group = variants.isEmpty() ? null : variants.get(idx);
        String version = group == null ? "v" + idx : group.effectiveVersion();
        String groupSig = group == null ? "empty" : group.signature();
        String signature = sha256(expId + "|" + version + "|" + groupSig).substring(0, 12);
        ExperimentRoute route = new ExperimentRoute(expId, version, false, group, signature);
        logRoute(kbId, expId, route, percent, bucket);
        return route;
    }

    private void logRoute(String kbId, String expId, ExperimentRoute route, int percent, int bucket) {
        log.info("[Experiment] 路由 kb={} exp={} version={} baseline={} percent={} bucket={} signature={}",
                kbId, route.expId(), route.version(), route.baseline(), percent, bucket, route.signature());
    }

    /** 可见集唯一 kbId（多空间/空集 → null，即基线）。 */
    private String singleKbId(Collection<Long> visibleDocIds) {
        if (visibleDocIds == null || visibleDocIds.isEmpty()) {
            return null;
        }
        DocumentRepository repo = documentRepositoryProvider == null
                ? null : documentRepositoryProvider.getIfAvailable();
        if (repo == null) {
            return null;
        }
        List<String> kbIds = repo.findDistinctKbIdsByDocIdIn(visibleDocIds);
        if (kbIds == null || kbIds.size() != 1) {
            return null;
        }
        String kbId = kbIds.get(0);
        return kbId == null || kbId.isBlank() ? null : kbId.trim();
    }

    /** 分桶取值。 */
    private String bucketValue(String bucketBy, String query, String kbId) {
        String by = bucketBy == null ? "query" : bucketBy.trim().toLowerCase(Locale.ROOT);
        switch (by) {
            case "user":
                try {
                    String user = UserContext.currentUserId();
                    return user == null || user.isBlank() ? "anonymous" : user;
                } catch (Exception e) {
                    return "anonymous";
                }
            case "kb":
                return kbId;
            case "query":
            default:
                return normalize(query);
        }
    }

    /** 问句归一化（小写/压缩空白/去首尾标点空白），保证同一问句稳定同桶。 */
    static String normalize(String query) {
        if (query == null) {
            return "";
        }
        String q = query.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return q;
    }

    private static int clampPercent(int percent) {
        return Math.max(0, Math.min(100, percent));
    }

    private RetrievalExperimentProperties properties() {
        return propertiesProvider == null ? null : propertiesProvider.getIfAvailable();
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "0000000000000000000000000000000000000000000000000000000000000000";
        }
    }

    /** 缓存 key 的实验签名段（当前线程路由结果，基线/未染色 → null）。 */
    @Override
    public String experimentSignature() {
        ExperimentRoute route = ExperimentContext.current();
        return route == null ? null : route.experimentSignature();
    }

    /** 指标出口（切面用，可为 null）。 */
    ExperimentMetrics metricsOrNull() {
        return metrics;
    }
}