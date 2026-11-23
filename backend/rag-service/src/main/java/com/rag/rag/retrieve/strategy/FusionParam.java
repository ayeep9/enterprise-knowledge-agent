package com.rag.rag.retrieve.strategy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 融合参数快照 FusionParam（P21 排序策略扩展）
 * ----------------------------------------------------------------------------
 * 每次检索从 {@code RetrievalFusionSettings} 现取一次参数快照（Environment 直读，
 * 因此 Nacos 改配置后**下一次检索即生效**，无需重启、无需 @RefreshScope 重建 Bean）。
 *
 * `signature()` 把「策略名 + RRF k + 双路权重 + 归一化开关 + 灰度启用列表」压成
 * 12 位短哈希，写入检索缓存 key（P20 key 结构追加一段 strategySig）：
 *   - 切策略 / 调权重 → 签名变化 → 缓存自然 miss 并回源，避免旧策略分片污染；
 *   - 切回原参数 → 签名复现 → 命中原有缓存（门禁③）。
 *
 * @param name              策略名（已归一：rrf | linear-weight | raw）
 * @param rrfK              RRF 平滑常数 k（仅 rrf 生效，clamp 1..1000）
 * @param vectorWeight      向量路权重（linear-weight / raw 生效，clamp 0..10）
 * @param bm25Weight        BM25 路权重（同上）
 * @param normalize         是否做 min-max 归一化（linear-weight 生效）
 * @param enabledStrategies 灰度启用列表（空 = 全部启用）
 */
public record FusionParam(String name, int rrfK, double vectorWeight, double bm25Weight,
                          boolean normalize, List<String> enabledStrategies) {

    /** 签名版本前缀：算法调整时递增，可强制全量缓存失效。 */
    public static final String SIGNATURE_VERSION = "f1";

    /** 紧凑构造：null 列表归一为空列表（表示「全部启用」）。 */
    public FusionParam {
        enabledStrategies = enabledStrategies == null ? List.of() : List.copyOf(enabledStrategies);
    }

    /**
     * 该策略是否被灰度开关启用。
     *
     * @param strategy 策略别名（大小写不敏感）
     * @return true=启用；启用列表为空视为全部启用
     */
    public boolean enabled(String strategy) {
        if (enabledStrategies.isEmpty()) {
            return true;
        }
        String s = norm(strategy);
        for (String e : enabledStrategies) {
            if (norm(e).equals(s)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 参数签名（sha256 前 12 位十六进制）。
     *
     * @return 稳定短哈希；同参数必同值，供缓存 key 隔离使用
     */
    public String signature() {
        List<String> sorted = new ArrayList<>(enabledStrategies.size());
        for (String e : enabledStrategies) {
            sorted.add(norm(e));
        }
        sorted.sort(String::compareTo);
        String canonical = SIGNATURE_VERSION + '|' + norm(name) + '|' + rrfK + '|'
                + round(vectorWeight) + '|' + round(bm25Weight) + '|' + normalize + '|'
                + String.join(",", sorted);
        return sha256(canonical, 12);
    }

    /** 参数摘要（日志/接口展示用）。 */
    public String describe() {
        return name + "(k=" + rrfK + ",vw=" + round(vectorWeight) + ",bw=" + round(bm25Weight)
                + ",norm=" + normalize + ",enabled=" + enabledStrategies + ")";
    }

    /** 别名归一（大小写/下划线/空格 → 小写连字符）。 */
    public static String norm(String s) {
        if (s == null) {
            return "";
        }
        return s.trim().toLowerCase().replace('_', '-').replace(' ', '-');
    }

    private static double round(double v) {
        return Math.round(v * 1000.0d) / 1000.0d;
    }

    /** 短哈希工具（UTF-8 + SHA-256 + 取前 n 位十六进制）。 */
    static String sha256(String text, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.substring(0, Math.min(len, sb.length()));
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
