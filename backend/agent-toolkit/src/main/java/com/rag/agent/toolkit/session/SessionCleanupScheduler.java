package com.rag.agent.toolkit.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * TTL 淘汰定时任务（P13 交付物 1 配套，门禁②）。
 *
 * 每 cleanup-fixed-delay-ms 扫描一批到期会话并标记 EXPIRED；
 * ai.agent.toolkit.session.cleanup-enabled=false 时直接跳过（热生效）。
 */
public class SessionCleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(SessionCleanupScheduler.class);

    private static final int BATCH = 100;

    private final SessionManager manager;

    /**
     * 构造。
     *
     * @param manager 会话管理器
     */
    public SessionCleanupScheduler(SessionManager manager) {
        this.manager = manager;
    }

    /** 定时清理。 */
    @Scheduled(fixedDelayString = "${ai.agent.toolkit.session.cleanup-fixed-delay-ms:60000}",
            initialDelayString = "${ai.agent.toolkit.session.cleanup-fixed-delay-ms:60000}")
    public void cleanup() {
        if (manager == null || !manager.cleanupEnabled()) {
            return;
        }
        try {
            int expired = manager.cleanupExpired(BATCH);
            if (expired > 0) {
                log.info("[Session] TTL 定时清理完成 淘汰={}个", expired);
            }
        } catch (RuntimeException ex) {
            log.warn("[Session] TTL 定时清理失败（下轮重试） err={}: {}", ex.getClass().getSimpleName(),
                    ex.getMessage());
        }
    }
}
