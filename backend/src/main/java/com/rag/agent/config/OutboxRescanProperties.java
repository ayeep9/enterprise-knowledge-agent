package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * A2：发件箱补偿重扫参数 OutboxRescanProperties（rag.outbox.rescan.*）
 * ----------------------------------------------------------------------------
 * 控制 OutboxCompensationScheduler：定时重扫 recycle_outbox.state=FAILED 的记录，
 * 按 operation 幂等补偿重试，attempts 指数退避，达上限转人工（NEEDS_MANUAL）。
 *
 * 演示代码（Demo）：单实例同步锁 + fixedDelay 轮询；
 * 生产推荐写法（Prod）：
 *   - 改用延迟队列/死信队列（RabbitMQ delayed-exchange / RocketMQ 延迟消息）驱动补偿，
 *     而非固定轮询扫表；多实例用 Redis SETNX 分布式锁或只让一个实例调度；
 *   - 转人工接 IM/工单系统（飞书/企业微信/Webhook），bad_cases 表加人工标注字段。
 */
@Data
@ConfigurationProperties(prefix = "rag.outbox.rescan")
public class OutboxRescanProperties {

    /**
     * 补偿重扫开关。演示默认开启；生产可用配置中心动态关闭（如外部依赖故障期暂停补偿）。
     */
    private boolean enabled = true;

    /**
     * 重扫间隔（毫秒），fixedDelay：上一轮结束到下一轮开始。默认 60_000ms（60s）。
     * 经 @Scheduled(fixedDelayString="${rag.outbox.rescan.fixed-delay-ms:60000}") 绑定。
     */
    private long fixedDelayMs = 60_000L;

    /**
     * 单条 FAILED 记录最大自动补偿次数（含首次业务失败后的重试）。达到即转人工。默认 3。
     */
    private int maxAttempts = 3;

    /**
     * 退避基数（毫秒）。第 n 次（attempts=n）补偿前，距上次更新需满足
     * now - updated_at >= backoffBaseMs * 2^attempts，否则本轮跳过（指数退避）。
     * 默认 10_000ms（10s）：attempts=1 等 10s、=2 等 20s、=3 等 40s。
     * 生产推荐写法：基数改 30s~数分钟，并接延迟队列替代轮询。
     */
    private long backoffBaseMs = 10_000L;
}
