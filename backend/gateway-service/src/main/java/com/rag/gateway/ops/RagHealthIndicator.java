package com.rag.gateway.ops;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P32 聚合健康指示器 RagHealthIndicator（contributor 名 rag）
 * ----------------------------------------------------------------------------
 * readiness 组聚合 MySQL/Redis/Milvus/MinIO/RabbitMQ/Nacos；探测结果按
 * rag.deploy.dependency.cache-ttl-ms 缓存，避免探针高频打爆中间件。
 * 任一依赖 DOWN → 整体 DOWN（readiness 不就绪，流量不进入）。
 * ============================================================================
 */
@Slf4j
@Component("rag")
public class RagHealthIndicator implements HealthIndicator {

    private final DependencyProber prober;
    private final DeployProperties props;
    private final StartupPreCheckService preCheck;

    private volatile long cachedAt;
    private volatile List<ProbeResult> cached = List.of();

    public RagHealthIndicator(DependencyProber prober, DeployProperties props, StartupPreCheckService preCheck) {
        this.prober = prober;
        this.props = props;
        this.preCheck = preCheck;
    }

    @Override
    public Health health() {
        List<ProbeResult> results = results();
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
        try {
            snapshot = List.copyOf(prober.probeAll());
            cached = snapshot;
            cachedAt = now;
            return snapshot;
        } catch (RuntimeException ex) {
            log.debug("[deploy] 健康探测异常，沿用上次结果: {}", ex.getMessage());
            return cached;
        }
    }
}