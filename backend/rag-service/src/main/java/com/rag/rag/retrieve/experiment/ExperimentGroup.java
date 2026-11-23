package com.rag.rag.retrieve.experiment;

import lombok.Data;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 实验分组参数 ExperimentGroup（P22 交付物 3）
 * ----------------------------------------------------------------------------
 * 一个实验版本（variant）可覆盖的检索参数子集。**字段全部用包装类型**：
 * null = 该字段不覆盖，沿用基线（P21 生效值），这是「实验只改自己关心的参数、
 * 其余保持线上现状」的关键；若用基本类型，未配置的字段会被绑成 0/false，
 * 实验组就会意外把 topK 打成 0、把重排关掉。
 *
 * 可覆盖项与 P21 参数一一对应：
 *   - 融合层：fusionStrategy / rrfK / vectorWeight / bm25Weight / normalize
 *   - 召回路：vectorTopK / bm25TopK
 *   - 重排层：rerankEnabled
 *
 * signature()：把「版本名 + 全部覆盖值」压成 sha256-12，写入 ExperimentRoute，
 * 最终进入缓存 key 的第 9 段（experimentSig）。同一实验版本改参数 → 签名变化 →
 * 缓存自然失效；参数改回 → 签名复现 → 可命中旧缓存。
 * ============================================================================
 */
@Data
public class ExperimentGroup {

    /** 版本标识（如 variant-A / variant-B），进入缓存 key 与指标 tag。 */
    private String version;

    /** 融合策略名（rrf | linear-weight | raw，支持别名；null=不覆盖）。 */
    private String fusionStrategy;

    /** RRF 平滑常数 k（null=不覆盖）。 */
    private Integer rrfK;

    /** 向量路权重（linear-weight / raw 生效；null=不覆盖）。 */
    private Double vectorWeight;

    /** BM25 路权重（同上；null=不覆盖）。 */
    private Double bm25Weight;

    /** 是否 min-max 归一化（null=不覆盖）。 */
    private Boolean normalize;

    /** 向量路召回 topK（null=不覆盖）。 */
    private Integer vectorTopK;

    /** BM25 路召回 topK（null=不覆盖）。 */
    private Integer bm25TopK;

    /** 重排开关（null=不覆盖）。 */
    private Boolean rerankEnabled;

    /** 版本名归一（空则 unknown）。 */
    public String effectiveVersion() {
        return version == null || version.isBlank() ? "unknown" : version.trim();
    }

    /** 是否没有任何覆盖项（纯标记版本，等价基线参数）。 */
    public boolean isEmpty() {
        return fusionStrategy == null && rrfK == null && vectorWeight == null && bm25Weight == null
                && normalize == null && vectorTopK == null && bm25TopK == null && rerankEnabled == null;
    }

    /** 签名原文（便于排障对照；不含随机/时间，保证稳定）。 */
    public String canonical() {
        return effectiveVersion() + '|' + fusionStrategy + '|' + rrfK + '|' + round(vectorWeight) + '|'
                + round(bm25Weight) + '|' + normalize + '|' + vectorTopK + '|' + bm25TopK + '|' + rerankEnabled;
    }

    /** 参数签名（sha256 前 12 位十六进制）。 */
    public String signature() {
        return sha256(canonical(), 12);
    }

    /** 接口/日志视图（驼峰字段名与 Nacos 键一一对应）。 */
    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", effectiveVersion());
        m.put("fusionStrategy", fusionStrategy);
        m.put("rrfK", rrfK);
        m.put("vectorWeight", vectorWeight);
        m.put("bm25Weight", bm25Weight);
        m.put("normalize", normalize);
        m.put("vectorTopK", vectorTopK);
        m.put("bm25TopK", bm25TopK);
        m.put("rerankEnabled", rerankEnabled);
        m.put("signature", signature());
        return m;
    }

    private static double round(Double v) {
        return v == null ? 0.0d : Math.round(v * 1000.0d) / 1000.0d;
    }

    /** 短哈希工具（UTF-8 + SHA-256 + 前 n 位十六进制）。 */
    static String sha256(String text, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.substring(0, Math.min(len, sb.length()));
        } catch (Exception e) {
            return Integer.toHexString(String.valueOf(text).hashCode());
        }
    }
}
