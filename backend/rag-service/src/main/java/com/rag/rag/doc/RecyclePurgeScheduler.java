package com.rag.rag.doc;

import com.rag.rag.config.RecycleProperties;
import com.rag.common.lock.LockService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * ============================================================================
 * 回收站过期自动清理 RecyclePurgeScheduler（P3 项9）
 * ----------------------------------------------------------------------------
 * 每天凌晨 3 点扫描：软删除时间早于（now - rag.recycle.retention-days）的文档，
 * 执行系统级 purge（删 MinIO + MySQL 行 + outbox 记 PURGE）。
 *
 * 演示代码（Demo）：
 *   - 单实例内存调度，rag.recycle.auto-purge-enabled=true 即开启；
 * 生产推荐写法（Prod）：
 *   - 多实例部署时本定时任务会在每个实例各跑一遍——purge 内部虽有 outbox 留痕，
 *     仍建议加分布式锁（Redis SETNX）或迁移到独立调度平台（XXL-Job / k8s CronJob）；
 *   - 清理失败由 outbox FAILED 重扫补偿，而非在此无限重试。
 */
@Slf4j
@EnableScheduling
@Component
public class RecyclePurgeScheduler {

    /** 回收站服务（复用 DocService.purgeExpiredRecycle） */
    private final DocService docService;

    /** 回收站参数 */
    private final RecycleProperties props;

    /** P3 分布式锁（多实例防并发 purge） */
    private final LockService lockService;

    /**
     * Spring 构造注入。
     *
     * @param docService 文档服务
     * @param props      回收站参数
     * @param lockService P3 分布式锁
     */
    public RecyclePurgeScheduler(DocService docService, RecycleProperties props,
                                 LockService lockService) {
        this.docService = docService;
        this.props = props;
        this.lockService = lockService;
    }

    /**
     * 每日凌晨 3 点扫描并 purge 过期软删文档。
     * cron = 秒 分 时 日 月 周：0 0 3 * * ?
     * P3：外层锁 rag:lock:recycle:purge（TTL 10min），多实例仅一个执行。
     */
    @Scheduled(cron = "0 0 3 * * ?")
    public void autoPurgeExpired() {
        if (!props.isAutoPurgeEnabled()) {
            return;
        }
        lockService.runWithLock("rag:lock:recycle:purge", Duration.ofMinutes(10), () -> {
            try {
                int purged = docService.purgeExpiredRecycle();
                if (purged > 0) {
                    log.info("[RecyclePurgeScheduler] 过期回收站自动清理完成 purge={}", purged);
                }
            } catch (Exception e) {
                // 演示代码：清理异常不影响服务运行，下次调度再来
                log.warn("[RecyclePurgeScheduler] 过期清理异常: {}", e.getMessage());
            }
        });
    }
}
