package com.rag.gateway.ops;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * P29/D4 优雅停机生命周期编排 GracefulShutdownLifecycle
 * ----------------------------------------------------------------------------
 * 问题：@PreDestroy 在 Tomcat 的 graceful shutdown 之后才执行，此时 SSE 已被
 * 容器排空，客户端只能看到 EOF，收不到 finishReason=server_shutdown。
 *
 * 方案：以 SmartLifecycle 注册比 WebServerGracefulShutdownLifecycle 更高的
 * phase（Integer.MAX_VALUE > Integer.MAX_VALUE-1024），Spring 关闭时先回调
 * 本类 stop()，完成「拒绝新请求 → SSE 下发 server_shutdown → 停 MQ/线程池 →
 * 注销 Nacos」后再放行 Tomcat 优雅关闭。
 *
 * 开关 rag.deploy.graceful-shutdown.enabled=false 时不介入，完全回退 Spring 默认。
 * ============================================================================
 */
@Slf4j
@Component
public class GracefulShutdownLifecycle implements SmartLifecycle {

    private final DeployProperties props;
    private final GracefulShutdownManager manager;

    private volatile boolean running = true;

    public GracefulShutdownLifecycle(DeployProperties props, GracefulShutdownManager manager) {
        this.props = props;
        this.manager = manager;
    }

    @Override
    public int getPhase() {
        // 必须高于 Spring Boot WebServerGracefulShutdownLifecycle 的
        // Integer.MAX_VALUE - 1024，保证在 Tomcat 排空之前执行。
        return Integer.MAX_VALUE;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    @Override
    public void stop(Runnable callback) {
        try {
            if (props.getGracefulShutdown().isEnabled() && !manager.isTerminated()) {
                log.info("[deploy] SmartLifecycle 触发优雅停机（先于 Tomcat graceful shutdown）");
                manager.doShutdown("smart-lifecycle", false);
            }
        } finally {
            running = false;
            callback.run();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }
}
