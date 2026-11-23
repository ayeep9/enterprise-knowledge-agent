package com.rag.rag.retrieve.experiment;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 实验路由结果 ExperimentRoute（P22）
 * ----------------------------------------------------------------------------
 * 一次检索请求的路由结论：命中哪个实验、哪个版本、是否基线、覆盖参数是什么。
 *
 * baseline=true 的两种来源：
 *   1) 未命中任何实验（空间不在白名单 / 框架关闭 / 无可见集 / 多空间）；
 *   2) 命中实验但未抽中流量（占比分流），此时 expId 保留实验 ID 便于指标看「基线对照」。
 *
 * experimentSignature() 是缓存 key 的第 9 段：**基线返回 null（不追加段）**，
 * 因此实验关闭/未抽中时 key 与 P21 完全一致（门禁③：停实验后签名回归基线标识）。
 * ============================================================================
 *
 * @param expId     实验 ID（基线为 "baseline"）
 * @param version   版本名（基线为 "baseline"）
 * @param baseline  是否走基线参数
 * @param group     覆盖参数（基线为 null）
 * @param signature 实验签名（sha256-12；基线为 null）
 */
public record ExperimentRoute(String expId, String version, boolean baseline,
                              ExperimentGroup group, String signature) {

    /** 基线路由常量 ID。 */
    public static final String BASELINE_EXP_ID = "baseline";

    /** 基线路由常量版本名。 */
    public static final String BASELINE_VERSION = "baseline";

    /**
     * 纯基线路由（全局唯一语义，不带任何覆盖）。
     *
     * 注意：record 组件 baseline 的访问器已占用 {@code baseline()} 签名，
     * 静态工厂必须换个名字，否则 record 访问器会被编译器判为非法。
     */
    public static ExperimentRoute baselineRoute() {
        return new ExperimentRoute(BASELINE_EXP_ID, BASELINE_VERSION, true, null, null);
    }

    /** 命中实验但未抽中流量的「实验基线」路由（expId 保留，便于指标对照）。 */
    public static ExperimentRoute experimentBaseline(String expId) {
        return new ExperimentRoute(expId == null ? BASELINE_EXP_ID : expId, BASELINE_VERSION, true, null, null);
    }

    /** 缓存 key 的实验签名段（null/blank = 不追加段，保持 P21 的 8 段结构）。 */
    public String experimentSignature() {
        return baseline ? null : signature;
    }

    /** 日志/接口标签，如 `exp1/variant-A`。 */
    public String label() {
        return expId + "/" + version;
    }

    /** 接口视图。 */
    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("expId", expId);
        m.put("version", version);
        m.put("baseline", baseline);
        m.put("signature", signature);
        m.put("group", group == null ? null : group.toView());
        return m;
    }
}
