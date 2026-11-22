package com.rag.kb.schedule;

import com.rag.common.lock.LockService;
import com.rag.kb.config.RecycleProperties;
import com.rag.kb.recycle.KbDocRecycleService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * ============================================================================
 * 回收站定时清理任务 KbRecycleCleanJob（P18）
 * ----------------------------------------------------------------------------
 * 每轮（fixedDelay 由 ai.kb.recycle.clean-fixed-delay-ms 热刷新驱动）：
 *   1. 用 Redis 分布式锁互斥（多实例只允许一个跑），拿不到锁直接跳轮；
 *   2. 按 TTL 分批硬删过期回收站文档（元数据 + MinIO 源文件 + 快照 + 双索引）；
 *   3. 批量重试 CLEAN_FAILED 文档的双索引清理。
 * 开关：ai.kb.recycle.enabled=false 或 clean-enabled=false 时整轮跳过（不自动清理）。
 * ============================================================================
 */
@Slf4j
@Component
public class KbRecycleCleanJob {

    private final KbDocRecycleService recycleService;
    private final RecycleProperties properties;
    private final LockService lockService;

    public KbRecycleCleanJob(KbDocRecycleService recycleService,
                             RecycleProperties properties,
                             LockService lockService) {
        this.recycleService = recycleService;
        this.properties = properties;
        this.lockService = lockService;
    }

    /** 调度入口（异常绝不打穿调度线程）。 */
    @Scheduled(fixedDelayString = "${ai.kb.recycle.clean-fixed-delay-ms:60000}",
            initialDelayString = "${ai.kb.recycle.clean-initial-delay-ms:30000}")
    public void scheduled() {
        try {
            runOnce();
        } catch (Throwable e) {
            log.warn("[KbRecycleJob] 本轮清理异常（不影响下轮）: {}", e.toString());
        }
    }

    /**
     * 执行一轮清理（加分布式锁）。
     *
     * @return 本轮硬删 + 修复成功的总条数
     */
    public int runOnce() {
        if (!properties.isEnabled()) {
            log.debug("[KbRecycleJob] 回收站总开关关闭，跳过本轮");
            return 0;
        }
        if (!properties.isCleanEnabled()) {
            log.debug("[KbRecycleJob] 定时清理开关关闭，跳过本轮");
            return 0;
        }
        Duration ttl = Duration.ofSeconds(properties.effectiveLockTtlSeconds());
        int total = lockService.callWithLock(KbDocRecycleService.CLEAN_LOCK_KEY, ttl, this::runBatch, () -> {
            log.info("[KbRecycleJob] 未获取到分布式锁 {}，本轮跳过（其他实例正在清理）",
                    KbDocRecycleService.CLEAN_LOCK_KEY);
            return 0;
        });
        log.debug("[KbRecycleJob] 本轮完成 processed={}", total);
        return total;
    }

    /** 无锁执行一批：TTL 硬删 + CLEAN_FAILED 重试。 */
    int runBatch() {
        int purged = recycleService.purgeExpiredBatch();
        int retried = recycleService.retryCleanBatch();
        if (purged + retried > 0) {
            log.info("[KbRecycleJob] 清理完成 硬删={} 索引修复={}", purged, retried);
        }
        return purged + retried;
    }
}
