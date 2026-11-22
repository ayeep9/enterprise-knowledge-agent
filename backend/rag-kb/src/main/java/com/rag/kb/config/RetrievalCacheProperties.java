package com.rag.kb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 检索缓存配置 RetrievalCacheProperties（P20，前缀 ai.kb.retrieval.cache）
 * ----------------------------------------------------------------------------
 * 全部键支持 Nacos 下发并热刷新（ConfigurationPropertiesRebinder 就地重绑）：
 *   总开关 / L1 开关 / L2 开关 / 是否缓存重排结果 / L1 TTL 与容量 /
 *   L2 TTL / key 前缀 / 超大结果集阈值 / 长 query 黑名单 /
 *   MQ 失效开关 / 预热开关与上限 / 指标开关 / 审计开关。
 *
 * 关闭 enabled 时检索装饰器直接 bypass，检索行为与 P19 完全一致（硬约束 1）。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "ai.kb.retrieval.cache")
public class RetrievalCacheProperties {

    /** 缓存总开关（false=装饰器 bypass，检索链路回退 P19 行为）。 */
    private boolean enabled = true;

    /** L1 本地 Caffeine 缓存开关（单实例高速兜底）。 */
    private boolean l1Enabled = true;

    /** L2 Redis 分布式缓存开关（多实例共享）。 */
    private boolean l2Enabled = true;

    /** 是否缓存「含重排结果」的检索结果（false=重排开启时直接穿透，不读不写缓存）。 */
    private boolean cacheReranked = true;

    /** L1 过期秒数（默认 30s：短 TTL 兜住瞬时重复问句，降低 Redis 往返）。 */
    private int l1TtlSeconds = 30;

    /** L1 最大条目数（超过后按 Caffeine W-TinyLFU 淘汰）。 */
    private int l1MaxEntries = 2000;

    /** L2 过期秒数（默认 300s）。 */
    private int l2TtlSeconds = 300;

    /** 缓存 key 统一前缀（改前缀等价于整体换一代缓存，便于灰度）。 */
    private String keyPrefix = "kb:retrieval:";

    /** 超大结果集不缓存阈值：结果分片数 > 该值则不写缓存（默认 20）。 */
    private int maxResultSize = 20;

    /** 长 query 黑名单阈值：query 字符数 > 该值不缓存（默认 200）。 */
    private int longQueryMaxChars = 200;

    /** query 完全匹配黑名单（大小写不敏感，命中即不读不写缓存）。 */
    private List<String> blacklistQueries = new ArrayList<>();

    /** 失效事件走 MQ 异步（false=同步本地失效，仅单实例语义正确）。 */
    private boolean mqEnabled = true;

    /** 预热能力开关（false=预热接口 503）。 */
    private boolean preheatEnabled = true;

    /** 单次预热 query 数上限。 */
    private int preheatMaxQueries = 50;

    /** 预热任务整体超时秒数（超过后标记失败，避免线程被长任务占住）。 */
    private int preheatTimeoutSeconds = 120;

    /** Micrometer 指标埋点开关。 */
    private boolean metricsEnabled = true;

    /** 管理操作（清空/预热）审计开关。 */
    private boolean auditEnabled = true;

    /**
     * 生效 L1 TTL（1~3600 秒）。
     *
     * @return 秒
     */
    public int effectiveL1TtlSeconds() {
        return Math.max(1, Math.min(3600, l1TtlSeconds));
    }

    /**
     * 生效 L2 TTL（1~86400 秒）。
     *
     * @return 秒
     */
    public int effectiveL2TtlSeconds() {
        return Math.max(1, Math.min(86400, l2TtlSeconds));
    }

    /**
     * 生效 L1 容量（16~100000）。
     *
     * @return 条目数
     */
    public long effectiveL1MaxEntries() {
        return Math.max(16L, Math.min(100000L, l1MaxEntries));
    }

    /**
     * 生效结果集阈值（1~500）。
     *
     * @return 分片数
     */
    public int effectiveMaxResultSize() {
        return Math.max(1, Math.min(500, maxResultSize));
    }

    /**
     * 生效长 query 阈值（8~100000）。
     *
     * @return 字符数
     */
    public int effectiveLongQueryMaxChars() {
        return Math.max(8, Math.min(100000, longQueryMaxChars));
    }

    /**
     * 生效预热 query 上限（1~500）。
     *
     * @return 条数
     */
    public int effectivePreheatMaxQueries() {
        return Math.max(1, Math.min(500, preheatMaxQueries));
    }

    /**
     * 生效预热超时（5~3600 秒）。
     *
     * @return 秒
     */
    public int effectivePreheatTimeoutSeconds() {
        return Math.max(5, Math.min(3600, preheatTimeoutSeconds));
    }

    /**
     * 生效 key 前缀（空则回退默认 kb:retrieval:）。
     *
     * @return 前缀
     */
    public String effectiveKeyPrefix() {
        String p = keyPrefix == null ? "" : keyPrefix.trim();
        return p.isEmpty() ? "kb:retrieval:" : p;
    }

    /**
     * query 是否被黑名单拦截（完全匹配，大小写不敏感）。
     *
     * @param query 原始问题
     * @return true=不缓存
     */
    public boolean blacklisted(String query) {
        if (query == null) {
            return true;
        }
        String q = query.trim();
        if (q.isEmpty()) {
            return true;
        }
        if (q.length() > effectiveLongQueryMaxChars()) {
            return true;
        }
        if (blacklistQueries == null || blacklistQueries.isEmpty()) {
            return false;
        }
        for (String b : blacklistQueries) {
            if (b != null && b.trim().equalsIgnoreCase(q)) {
                return true;
            }
        }
        return false;
    }
}
