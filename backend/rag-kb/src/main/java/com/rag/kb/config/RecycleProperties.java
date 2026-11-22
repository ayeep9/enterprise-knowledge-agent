package com.rag.kb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 知识库回收站配置 RecycleProperties（P18，前缀 ai.kb.recycle）
 * ----------------------------------------------------------------------------
 * 全部键均可由 Nacos 下发并热刷新（ConfigurationPropertiesRebinder 就地重绑）：
 * 总开关、快照开关、回收站 TTL、定时清理开关/间隔、单批上限、快照保留数量、锁 TTL。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "ai.kb.recycle")
public class RecycleProperties {

    /** 回收站总开关（false=回收站/快照/硬删接口 503，定时清理不执行）。 */
    private boolean enabled = true;

    /** 版本快照开关（false=覆盖上传不生成快照，回滚接口 503）。 */
    private boolean snapshotEnabled = true;

    /** 回收站保留时长（秒，默认 7 天）。 */
    private long ttlSeconds = 7L * 24 * 3600;

    /** 定时清理开关（false=只保留人工硬删，不自动清理）。 */
    private boolean cleanEnabled = true;

    /** 定时清理间隔（毫秒，fixedDelay）。 */
    private long cleanFixedDelayMs = 60000L;

    /** 定时清理首次延迟（毫秒）。 */
    private long cleanInitialDelayMs = 30000L;

    /** 单批清理数量上限（TTL 硬删 / CLEAN_FAILED 重试共用）。 */
    private int maxBatch = 50;

    /** 单文档快照保留数量上限（超出删除最旧快照及其 MinIO 副本）。 */
    private int maxSnapshots = 5;

    /** 分布式锁 TTL（秒），防止多实例同时清理。 */
    private long lockTtlSeconds = 300L;

    /** 生效的 TTL（至少 60 秒，避免误配把文档秒删）。 */
    public long effectiveTtlSeconds() {
        return Math.max(60L, ttlSeconds);
    }

    /** 生效的单批上限（1~500）。 */
    public int effectiveMaxBatch() {
        return Math.max(1, Math.min(500, maxBatch));
    }

    /** 生效的快照上限（1~50）。 */
    public int effectiveMaxSnapshots() {
        return Math.max(1, Math.min(50, maxSnapshots));
    }

    /** 生效的清理间隔（至少 5 秒）。 */
    public long effectiveCleanFixedDelayMs() {
        return Math.max(5000L, cleanFixedDelayMs);
    }

    /** 生效的首次延迟（至少 1 秒）。 */
    public long effectiveCleanInitialDelayMs() {
        return Math.max(1000L, cleanInitialDelayMs);
    }

    /** 生效的锁 TTL（至少 30 秒）。 */
    public long effectiveLockTtlSeconds() {
        return Math.max(30L, lockTtlSeconds);
    }
}
