package com.rag.rag.retrieve.experiment;

import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 实验配置校验器 ExperimentValidator（P22 交付物 8，门禁④）
 * ----------------------------------------------------------------------------
 * 校验项：
 *   1) expId 非空且全局唯一（重复定义 → 后者拒绝）；
 *   2) 启用的实验必须有 variants（否则无法选版本 → 拒绝）；
 *   3) 流量占比必须在 0–100（越界 → 拒绝，绝不静默截断成别的实验语义）；
 *   4) variants 数不得超过 max-variants；
 *   5) **同一个 kbId 只能归属一个实验**：按配置顺序先到先得，后到的整个实验被拒绝
 *      （而不是只剔除冲突空间 —— 半个实验生效比不生效更难解释）。
 *
 * 校验结果按配置指纹缓存：路由每请求都会调用，重复校验没有意义；
 * 指纹包含 expId/enabled/percent/kbIds/每个 variant 的参数签名，任何字段变化都会失效。
 * ============================================================================
 */
@Slf4j
public class ExperimentValidator {

    /** 被拒绝的实验（expId + 原因），接口/日志展示。 */
    public record Reject(String expId, String reason) {
    }

    /** 校验结果。 */
    public record Result(List<ExperimentSpec> accepted, List<Reject> rejected, String fingerprint) {

        /** 按 expId 查已接受实验。 */
        public ExperimentSpec find(String expId) {
            if (expId == null) {
                return null;
            }
            for (ExperimentSpec s : accepted) {
                if (expId.equals(s.getExpId())) {
                    return s;
                }
            }
            return null;
        }
    }

    private final int maxVariants;

    private volatile String cachedFingerprint;

    private volatile Result cached;

    /**
     * 构造注入。
     *
     * @param maxVariants 单实验最大版本数（`rag.retrieval.experiment.max-variants`）
     */
    public ExperimentValidator(int maxVariants) {
        this.maxVariants = maxVariants <= 0 ? 5 : maxVariants;
    }

    /**
     * 校验实验列表（带指纹缓存）。
     *
     * @param specs 配置列表（可为 null）
     * @return 接受/拒绝结果（永不为 null）
     */
    public Result validate(List<ExperimentSpec> specs) {
        List<ExperimentSpec> list = specs == null ? List.of() : specs;
        String fp = fingerprint(list);
        Result hit = cached;
        if (hit != null && fp.equals(cachedFingerprint)) {
            return hit;
        }
        synchronized (this) {
            if (cached != null && fp.equals(cachedFingerprint)) {
                return cached;
            }
            Result fresh = doValidate(list, fp);
            this.cached = fresh;
            this.cachedFingerprint = fp;
            return fresh;
        }
    }

    private Result doValidate(List<ExperimentSpec> list, String fp) {
        List<ExperimentSpec> accepted = new ArrayList<>();
        List<Reject> rejected = new ArrayList<>();
        Set<String> seenExpIds = new LinkedHashSet<>();
        Map<String, String> kbOwner = new HashMap<>();
        for (ExperimentSpec spec : list) {
            String expId = spec == null || spec.getExpId() == null ? "" : spec.getExpId().trim();
            if (expId.isEmpty()) {
                rejected.add(new Reject("", "实验缺少 expId，已忽略"));
                log.warn("[Experiment] 实验配置缺少 expId，已忽略");
                continue;
            }
            if (!seenExpIds.add(expId)) {
                rejected.add(new Reject(expId, "expId 重复定义，已忽略后者"));
                log.warn("[Experiment] 实验 {} expId 重复定义，已忽略后者", expId);
                continue;
            }
            if (spec.getTrafficPercent() < 0 || spec.getTrafficPercent() > 100) {
                rejected.add(new Reject(expId, "流量占比 " + spec.getTrafficPercent() + " 越界（0-100）"));
                log.warn("[Experiment] 实验 {} 流量占比 {} 越界（0-100），已拒绝加载", expId, spec.getTrafficPercent());
                continue;
            }
            if (spec.isEnabled() && (spec.getVariants() == null || spec.getVariants().isEmpty())) {
                rejected.add(new Reject(expId, "缺少 variants 版本配置"));
                log.warn("[Experiment] 实验 {} 未配置 variants，已拒绝加载", expId);
                continue;
            }
            if (spec.getVariants() != null && spec.getVariants().size() > maxVariants) {
                rejected.add(new Reject(expId, "variants 数 " + spec.getVariants().size()
                        + " 超过上限 " + maxVariants));
                log.warn("[Experiment] 实验 {} variants 数 {} 超过上限 {}，已拒绝加载",
                        expId, spec.getVariants().size(), maxVariants);
                continue;
            }
            if (spec.isEnabled() && spec.effectivePercent() > 0) {
                String conflict = firstConflict(spec, kbOwner);
                if (conflict != null) {
                    rejected.add(new Reject(expId, "与实验 " + kbOwner.get(conflict)
                            + " 冲突（" + conflict + " 已归属 " + kbOwner.get(conflict) + "）"));
                    log.warn("[Experiment] 实验 {} 与实验 {} 冲突（{} 已归属 {}），拒绝加载",
                            expId, kbOwner.get(conflict), conflict, kbOwner.get(conflict));
                    continue;
                }
                claim(spec, kbOwner);
            }
            accepted.add(spec);
        }
        if (!rejected.isEmpty()) {
            log.warn("[Experiment] 配置校验完成 接受={} 拒绝={} 拒绝明细={}", accepted.size(), rejected.size(), rejected);
        }
        return new Result(List.copyOf(accepted), List.copyOf(rejected), fp);
    }

    /** 返回第一个已被别的实验占用的 kbId（null=无冲突）。 */
    private String firstConflict(ExperimentSpec spec, Map<String, String> kbOwner) {
        if (spec.getKbIds() == null) {
            return null;
        }
        for (String kb : spec.getKbIds()) {
            if (kb == null || kb.isBlank()) {
                continue;
            }
            String owner = kbOwner.get(kb.trim());
            if (owner != null && !owner.equals(spec.getExpId().trim())) {
                return kb.trim();
            }
        }
        return null;
    }

    private void claim(ExperimentSpec spec, Map<String, String> kbOwner) {
        if (spec.getKbIds() == null) {
            return;
        }
        for (String kb : spec.getKbIds()) {
            if (kb != null && !kb.isBlank()) {
                kbOwner.put(kb.trim(), spec.getExpId().trim());
            }
        }
    }

    /** 配置指纹（决定缓存是否有效）。 */
    private static String fingerprint(List<ExperimentSpec> list) {
        StringBuilder sb = new StringBuilder();
        for (ExperimentSpec s : list) {
            sb.append(s == null ? "null" : s.fingerprint()).append('#');
        }
        return sb.toString();
    }
}
