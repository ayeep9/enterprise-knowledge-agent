package com.rag.rag.doc;

import com.rag.rag.config.OutboxRescanProperties;
import com.rag.common.entity.OutboxEntity;
import com.rag.common.lock.LockService;
import com.rag.common.repository.OutboxRepository;
import com.rag.common.obs.BadCaseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * ============================================================================
 * A2（审查报告 R2 观察#4）：发件箱补偿重扫 OutboxCompensationScheduler
 * ----------------------------------------------------------------------------
 * 定时（默认 60s）扫描 recycle_outbox.state=FAILED 且 attempts<max 的记录，
 * 按 operation 幂等补偿重试（SOFT_DELETE/RESTORE/PURGE）：
 *   - 重试成功 → outbox 置 SUCCEEDED；
 *   - 重试失败 → attempts++，按指数退避（backoffBaseMs * 2^attempts）下轮再试；
 *   - attempts 达上限（默认 3）→ 转人工：置 NEEDS_MANUAL + [ALERT][NEEDS_MANUAL]
 *     告警日志 + bad_cases 登记（detail 标注 NEEDS_MANUAL），此后不再自动重试。
 *
 * 防并发（演示 vs 生产）：
 *   - 演示代码（Demo）：单实例 JVM 内 synchronized(lock) 即可保证同一时刻只有一个
 *     重扫循环在跑；
 *   - 生产推荐写法（Prod）：多实例部署时每个实例都会触发 @Scheduled，必须加分布式锁。
 *     可直接用 Redis SETNX 简化实现（伪代码）：
 *       Boolean ok = redisTemplate.opsForValue()
 *           .setIfAbsent("lock:outbox:rescan", "1", Duration.ofMinutes(2));
 *       if (Boolean.TRUE.equals(ok)) { try { doRescan(); } finally { redisTemplate.delete(...); } }
 *     或迁移到延迟队列/死信队列（RabbitMQ delayed-exchange / RocketMQ）驱动，
 *     彻底避免轮询扫表，配合死信队列达到 max 后进死信交换机转人工工单。
 *
 * 幂等：补偿逻辑全部委托 DocService.compensate(OutboxEntity)，其内部保证
 * 「执行前查状态、Milvus/BM25/MinIO 删除可安全重复（404 视为成功）」，见 DocService 注释。
 */
@Slf4j
@EnableScheduling
@Component
public class OutboxCompensationScheduler {

    /** 发件箱仓库 */
    private final OutboxRepository outboxRepo;

    /** 文档服务（提供幂等 compensate 能力） */
    private final DocService docService;

    /** 坏例登记（转人工时登记 NEEDS_MANUAL） */
    private final BadCaseService badCase;

    /** 重扫参数 */
    private final OutboxRescanProperties props;

    /** P3 分布式锁（多实例防并发重扫；单实例行为不变） */
    private final LockService lockService;

    /** 单实例防并发锁（演示，保留作为进程内兜底）。 */
    private final Object lock = new Object();

    /**
     * Spring 构造注入。
     *
     * @param outboxRepo 发件箱仓库
     * @param docService 文档服务
     * @param badCase    坏例服务
     * @param props      重扫参数
     * @param lockService P3 分布式锁
     */
    public OutboxCompensationScheduler(OutboxRepository outboxRepo,
                                       DocService docService,
                                       BadCaseService badCase,
                                       OutboxRescanProperties props,
                                       LockService lockService) {
        this.outboxRepo = outboxRepo;
        this.docService = docService;
        this.badCase = badCase;
        this.props = props;
        this.lockService = lockService;
    }

    /**
     * 定时重扫入口。fixedDelay 可配置 rag.outbox.rescan.fixed-delay-ms，默认 60s。
     * P3：外层套分布式锁 rag:lock:outbox:rescan（TTL 2min > 一轮重扫最长时间）；
     *     多实例时仅抢到锁的实例执行，其余跳过本轮；锁不可达降级为跳过（不重复补偿）。
     */
    @Scheduled(fixedDelayString = "${rag.outbox.rescan.fixed-delay-ms:60000}")
    public void rescan() {
        if (!props.isEnabled()) {
            return;
        }
        lockService.runWithLock("rag:lock:outbox:rescan", Duration.ofMinutes(2), this::doRescan);
    }

    /** 真正的重扫逻辑（进程内 synchronized 兜底 + 原来的扫表补偿）。 */
    private void doRescan() {
        // 演示：单实例同步锁防并发（生产：Redis SETNX 分布式锁）
        synchronized (lock) {
            List<OutboxEntity> failed;
            try {
                failed = outboxRepo.findByStateOrderByCreatedAtAsc(OutboxEntity.STATE_FAILED);
            } catch (Exception e) {
                // 查库异常不影响服务，下轮再来
                log.warn("[OutboxCompensationScheduler] 扫描 FAILED outbox 异常: {}", e.getMessage());
                return;
            }
            if (failed.isEmpty()) {
                return;
            }
            log.info("[OutboxCompensationScheduler] 发现 {} 条 FAILED outbox，开始补偿", failed.size());
            for (OutboxEntity o : failed) {
                try {
                    processOne(o);
                } catch (Exception e) {
                    // 单条异常不中断整轮
                    log.warn("[OutboxCompensationScheduler] 处理 outbox id={} 异常: {}",
                            o.getId(), e.getMessage());
                }
            }
        }
    }

    /**
     * 处理单条 FAILED outbox：退避判断 → 尝试补偿 → 成功置 SUCCEEDED / 失败 attempts++ / 达上限转人工。
     *
     * @param o FAILED 记录
     */
    private void processOne(OutboxEntity o) {
        int attempts = o.getAttempts() == null ? 0 : o.getAttempts();

        // 1) 已达上限 → 转人工（幂等：NEEDS_MANUAL 状态的记录不会被 FAILED 查询扫到，双保险）
        if (attempts >= props.getMaxAttempts()) {
            escalateToManual(o, attempts);
            return;
        }

        // 2) 指数退避：距上次更新不足 backoffBaseMs * 2^attempts → 本轮跳过
        long waitMs = backoffMs(attempts);
        LocalDateTime updatedAt = o.getUpdatedAt() == null ? o.getCreatedAt() : o.getUpdatedAt();
        if (updatedAt != null) {
            long sinceMs = Math.max(0, Duration.between(updatedAt, LocalDateTime.now()).toMillis());
            if (sinceMs < waitMs) {
                if (log.isDebugEnabled()) {
                    log.debug("[OutboxCompensationScheduler] id={} 退避中 {}ms<{}ms，跳过",
                            o.getId(), sinceMs, waitMs);
                }
                return;
            }
        }

        // 3) 尝试补偿（DocService 内幂等）
        try {
            docService.compensate(o);
            o.setAttempts(attempts + 1);
            o.setState(OutboxEntity.STATE_SUCCEEDED);
            o.setErrorMsg(null);
            o.setUpdatedAt(LocalDateTime.now());
            outboxRepo.save(o);
            log.info("[OutboxCompensationScheduler] 补偿成功 id={}, docId={}, op={}, attempts={}->{}",
                    o.getId(), o.getDocId(), o.getOperation(), attempts, o.getAttempts());
        } catch (Exception e) {
            int next = attempts + 1;
            String msg = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
            o.setAttempts(next);
            o.setErrorMsg(msg.length() > 1000 ? msg.substring(0, 1000) : msg);
            o.setUpdatedAt(LocalDateTime.now());
            if (next >= props.getMaxAttempts()) {
                // 本次重试后达上限：直接转人工（escalateToManual 内部置 NEEDS_MANUAL 并落库，
                // 此处不再先存一次 FAILED，避免冗余写）
                escalateToManual(o, next);
            } else {
                outboxRepo.save(o);
                log.warn("[OutboxCompensationScheduler] 补偿失败 id={}, docId={}, op={}, attempts={}/{}, err={}",
                        o.getId(), o.getDocId(), o.getOperation(), next, props.getMaxAttempts(), msg);
            }
        }
    }

    /**
     * 指数退避毫秒数（包级可见，便于单测）：backoffBaseMs * 2^attempts。
     *
     * @param attempts 已重试次数（0 起）
     * @return 距上次更新需等待的毫秒数
     */
    long backoffMs(int attempts) {
        // 2^attempts（attempts 上限 maxAttempts≈3，不会溢出）
        return props.getBackoffBaseMs() * (1L << attempts);
    }

    /**
     * 转人工：置 NEEDS_MANUAL + 告警日志 + bad_cases 登记。
     *
     * @param o        outbox 记录
     * @param attempts 已尝试次数
     */
    private void escalateToManual(OutboxEntity o, int attempts) {
        // 幂等：已是 NEEDS_MANUAL 不重复登记
        if (OutboxEntity.STATE_NEEDS_MANUAL.equals(o.getState())) {
            return;
        }
        o.setState(OutboxEntity.STATE_NEEDS_MANUAL);
        String prev = o.getErrorMsg() == null ? "" : o.getErrorMsg();
        o.setErrorMsg(("[NEEDS_MANUAL] 自动补偿 " + attempts + " 次仍失败，转人工处理: " + prev));
        if (o.getErrorMsg().length() > 1000) {
            o.setErrorMsg(o.getErrorMsg().substring(0, 1000));
        }
        o.setUpdatedAt(LocalDateTime.now());
        outboxRepo.save(o);
        log.error("[ALERT][NEEDS_MANUAL] outbox id={}, docId={}, op={} 自动补偿达上限({}次)，转人工: {}",
                o.getId(), o.getDocId(), o.getOperation(), attempts, prev);
        badCase.recordToolError(
                "outbox 转人工 docId=" + o.getDocId(),
                "[NEEDS_MANUAL] " + o.getOperation() + " 补偿 attempts=" + attempts + " 仍失败: " + prev);
    }
}
