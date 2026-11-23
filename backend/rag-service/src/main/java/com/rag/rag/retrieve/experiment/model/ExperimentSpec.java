package com.rag.rag.retrieve.experiment.model;

import com.rag.rag.retrieve.experiment.ExperimentGroup;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 实验定义 ExperimentSpec（P22 交付物 2）
 * ----------------------------------------------------------------------------
 * 一条实验 = 实验 ID + 生效空间白名单 + 流量占比 + 若干版本（variant）。
 *
 * 路由语义（门禁①）：
 *   - 只对 kbIds 白名单内的空间生效（支持 "*" 通配仅用于测试/全量灰度）；
 *   - 空间内请求按「稳定哈希分桶」抽 trafficPercent% 进入实验，其余走基线；
 *     分桶键由 bucketBy 决定（query=同一问句稳定同组；user=同一用户稳定同组；kb=整个空间同组）；
 *   - 进入实验的请求再按第二个哈希选择一个 variant（多版本均分流量）。
 *
 * 约束：同一个 kbId 只能归属一个实验（由 ExperimentValidator 保证，门禁④）。
 * ============================================================================
 */
@Data
public class ExperimentSpec {

    /** 实验 ID（全局唯一，进入缓存签名/指标 tag/审计）。 */
    private String expId;

    /** 实验名称（可读，仅展示用）。 */
    private String name;

    /** 是否启用（false=该实验不参与路由，所有空间走基线）。 */
    private boolean enabled = true;

    /** 生效空间白名单（kbId 列表；"*"=全部空间）。 */
    private List<String> kbIds = new ArrayList<>();

    /** 实验流量占比 0–100（进入实验的请求百分比）。 */
    private int trafficPercent = 0;

    /** 实验版本列表（至少一个；路由按第二哈希在其中选择）。 */
    private List<ExperimentGroup> variants = new ArrayList<>();

    /** 分桶维度：query（默认）| user | kb（空=沿用全局 bucket-by）。 */
    private String bucketBy;

    /** 备注（展示用）。 */
    private String note;

    /** 流量占比收敛到 0–100。 */
    public int effectivePercent() {
        return Math.max(0, Math.min(100, trafficPercent));
    }

    /** 是否在启用状态且流量 > 0（可被路由选中）。 */
    public boolean routable() {
        return enabled && effectivePercent() > 0 && variants != null && !variants.isEmpty();
    }

    /** 是否命中该空间（白名单为空=不命中，需显式配置才生效，避免误伤全站）。 */
    public boolean matchesKb(String kbId) {
        if (kbId == null || kbId.isBlank() || kbIds == null || kbIds.isEmpty()) {
            return false;
        }
        for (String k : kbIds) {
            if (k == null) {
                continue;
            }
            String v = k.trim();
            if ("*".equals(v) || v.equals(kbId)) {
                return true;
            }
        }
        return false;
    }

    /** 取第 idx 个版本（越界回退第一个；空列表返回 null）。 */
    public ExperimentGroup variantOf(int idx) {
        if (variants == null || variants.isEmpty()) {
            return null;
        }
        int i = Math.floorMod(idx, variants.size());
        return variants.get(i);
    }

    /** 版本名列表（展示/校验用）。 */
    public List<String> versionNames() {
        List<String> out = new ArrayList<>();
        if (variants != null) {
            for (ExperimentGroup g : variants) {
                out.add(g == null ? "null" : g.effectiveVersion());
            }
        }
        return out;
    }

    /** 稳定指纹（配置变更检测/校验缓存用，不用于缓存 key）。 */
    public String fingerprint() {
        StringBuilder sb = new StringBuilder();
        sb.append(expId).append('|').append(enabled).append('|').append(effectivePercent()).append('|')
                .append(bucketBy).append('|').append(kbIds).append('|');
        if (variants != null) {
            for (ExperimentGroup g : variants) {
                sb.append(g == null ? "null" : g.canonical()).append(';');
            }
        }
        return sb.toString();
    }

    /** 接口视图。 */
    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("expId", expId);
        m.put("name", name);
        m.put("enabled", enabled);
        m.put("kbIds", kbIds == null ? List.of() : List.copyOf(kbIds));
        m.put("trafficPercent", effectivePercent());
        m.put("configuredPercent", trafficPercent);
        m.put("bucketBy", bucketBy);
        m.put("variants", variants == null ? List.of()
                : variants.stream().map(g -> g == null ? Map.of() : g.toView()).toList());
        m.put("versionNames", versionNames());
        m.put("note", note);
        return m;
    }
}
