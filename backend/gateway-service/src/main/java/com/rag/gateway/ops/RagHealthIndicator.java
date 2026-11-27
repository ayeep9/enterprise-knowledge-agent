package com.rag.gateway.ops;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * ============================================================================
 * P32 聚合健康指示器 RagHealthIndicator（contributor 名 rag）
 * ----------------------------------------------------------------------------
 * readiness 组聚合 MySQL/Redis/Milvus/MinIO/RabbitMQ/Nacos；探测结果按
 * rag.deploy.dependency.cache-ttl-ms 缓存，避免探针高频打爆中间件。
 * 任一依赖 DOWN → 整体 DOWN（readiness 不就绪，流量不进入）。
 *
 * P29/D6：探测在独立单线程执行器中运行，受 rag.deploy.dependency.probe-timeout-ms
 * 总预算约束；依赖（如 MySQL 断连时的 Hikari）阻塞超过预算时立即返回 DOWN，
 * 不再让 readiness 请求被拖到超时。
 * ============================================================================
 */
@Slf4j
@Component("rag")
public class RagHealthIndicator implements HealthIndicator {

    private final DependencyProber prober;
    private final DeployProperties props;
    private final StartupPreCheckService preCheck;

    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rag-health-probe");
        thread.setDaemon(true);
        return thread;
    });

    private volatile long cachedAt;
    private volatile List<ProbeResult> cached = List.of();
    private volatile boolean timedOut;

    public RagHealthIndicator(DependencyProber prober, DeployProperties props, StartupPreCheckService preCheck) {
        this.prober = prober;
        this.props = props;
        this.preCheck = preCheck;
    }

    @Override
    public Health health() {
        List<ProbeResult> results = results();
        if (timedOut) {
            return Health.down()
                    .withDetail("reason", "dependency probe timeout")
                    .withDetail("timeoutMs", probeTimeoutMs())
                    .withDetail("startupCheckCompleted", preCheck.isCompleted())
                    .build();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        List<String> down = new ArrayList<>();
        for (ProbeResult r : results) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("up", r.up());
            item.put("latencyMs", r.latencyMs());
            item.put("detail", r.detail());
            details.put(r.name(), item);
            if (!r.up() && !"config".equals(r.name())) {
                down.add(r.name());
            }
        }
        Health.Builder builder = down.isEmpty() ? Health.up() : Health.down();
        return builder.withDetail("dependencies", details)
                .withDetail("down", down)
                .withDetail("checkedAt", cachedAt)
                .withDetail("startupCheckCompleted", preCheck.isCompleted())
                .build();
    }

    private List<ProbeResult> results() {
        long ttl = Math.max(0L, props.getDependency().getCacheTtlMs());
        long now = System.currentTimeMillis();
        List<ProbeResult> snapshot = cached;
        if (!snapshot.isEmpty() && now - cachedAt <= ttl) {
            return snapshot;
        }
        Future<List<ProbeResult>> future = probeExecutor.submit(prober::probeAll);
        try {
            snapshot = List.copyOf(future.get(probeTimeoutMs(), TimeUnit.MILLISECONDS));
            timedOut = false;
            cached = snapshot;
            cachedAt = now;
            return snapshot;
        } catch (TimeoutException ex) {
            timedOut = true;
            future.cancel(true);
            log.warn("[deploy] 依赖探测超过 {}ms 预算，readiness 立即标记 DOWN", probeTimeoutMs());
            return cached;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            timedOut = true;
            return cached;
        } catch (ExecutionException ex) {
            log.debug("[deploy] 健康探测异常，沿用上次结果: {}", ex.getCause() == null
                    ? ex.getMessage() : ex.getCause().getMessage());
            timedOut = false;
            return cached;
        }
    }

    private long probeTimeoutMs() {
        return Math.max(200L, props.getDependency().getProbeTimeoutMs());
    }

    @PreDestroy
    void shutdown() {
        probeExecutor.shutdownNow();
    }
}
