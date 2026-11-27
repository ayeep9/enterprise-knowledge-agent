package com.rag.gateway.ops;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P32 启动前置自检 StartupPreCheckService
 * ----------------------------------------------------------------------------
 * 在 ApplicationReadyEvent 阶段执行（此时数据源/Flyway/Redis/Milvus/MinIO 已就绪）：
 *   1. 逐项探测 MySQL/Redis/Milvus/MinIO/RabbitMQ/Nacos；
 *   2. 校验 Flyway 版本一致性与关键配置；
 *   3. 结果写入内存报告，startup/readiness 探针读取（自检未完成 → 不就绪）。
 *
 * 失败策略：
 *   - Flyway 版本不一致 / 存在失败迁移 → 始终抛异常拒绝启动；
 *   - 其他依赖失败 → 默认只标记不就绪（fail-fast=false），便于中间件晚于应用启动；
 *   - fail-fast=true 时任一依赖失败即拒绝启动。
 *
 * 关闭 rag.deploy.startup-check.enabled=false → 不执行自检，探针恒为 UP（回退 P31）。
 * ============================================================================
 */
@Slf4j
@Service
public class StartupPreCheckService {

    private final DeployProperties props;
    private final DependencyProber prober;
    private final Environment environment;

    private volatile boolean completed;
    private volatile boolean success;
    private volatile long checkedAtEpochMs;
    private volatile long durationMs;
    private volatile List<ProbeResult> results = List.of();

    public StartupPreCheckService(DeployProperties props, DependencyProber prober, Environment environment) {
        this.props = props;
        this.prober = prober;
        this.environment = environment;
    }

    /**
     * 启动完成后执行自检。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!props.getStartupCheck().isEnabled()) {
            log.info("[deploy] 启动自检已关闭（rag.deploy.startup-check.enabled=false）");
            completed = true;
            success = true;
            checkedAtEpochMs = System.currentTimeMillis();
            return;
        }
        long start = System.currentTimeMillis();
        checkEmbedding();
        List<ProbeResult> probeResults = new ArrayList<>(prober.probeAll());
        boolean ok = probeResults.stream().allMatch(ProbeResult::up);
        boolean flywayBad = probeResults.stream()
                .anyMatch(r -> "flyway".equals(r.name()) && !r.up());
        boolean dbBad = probeResults.stream()
                .anyMatch(r -> "mysql".equals(r.name()) && !r.up());
        this.results = List.copyOf(probeResults);
        this.success = ok;
        this.completed = true;
        this.checkedAtEpochMs = System.currentTimeMillis();
        this.durationMs = this.checkedAtEpochMs - start;
        if (ok) {
            log.info("[deploy] 启动自检通过 {}ms: {}", durationMs, "all dependencies UP");
            return;
        }
        String summary = summary();
        log.warn("[deploy] 启动自检未通过 {}ms: {}", durationMs, summary);
        boolean failFast = props.getStartupCheck().isFailFast();
        if (flywayBad) {
            throw new IllegalStateException("[deploy] Flyway 版本校验失败，拒绝启动: " + summary);
        }
        if (failFast || (dbBad && props.getStartupCheck().isFailOnDatabaseDown())) {
            throw new IllegalStateException("[deploy] 启动自检失败（fail-fast），拒绝启动: " + summary);
        }
        log.warn("[deploy] 应用已启动但 readiness 保持 DOWN，待依赖恢复后自动转 UP");
    }

    /**
     * 当前自检报告（供探针与运维接口读取）。
     *
     * @return 报告
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", props.getStartupCheck().isEnabled());
        map.put("completed", completed);
        map.put("ok", success);
        map.put("checkedAt", checkedAtEpochMs == 0 ? null : Instant.ofEpochMilli(checkedAtEpochMs).toString());
        map.put("durationMs", durationMs);
        List<Map<String, Object>> items = new ArrayList<>();
        for (ProbeResult r : results) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", r.name());
            item.put("up", r.up());
            item.put("latencyMs", r.latencyMs());
            item.put("detail", r.detail());
            items.add(item);
        }
        map.put("results", items);
        return map;
    }

    /**
     * 是否已完成自检且全部通过。
     *
     * @return true=就绪
     */
    public boolean isReady() {
        return completed && success;
    }

    /**
     * 是否已完成自检（无论成败）。
     *
     * @return true=已执行
     */
    public boolean isCompleted() {
        return completed;
    }

    /**
     * 最近一次探测结果。
     *
     * @return 结果列表
     */
    public List<ProbeResult> lastResults() {
        return results;
    }

    /**
     * P29/D8：Embedding 地址缺失时告警，可选阻断启动。
     * 生产 compose 通过 RAG_EMBEDDING_BASE_URL 注入；本机契约默认回环 11434。
     */
    private void checkEmbedding() {
        String url = environment.getProperty("rag.embedding.base-url");
        if (url != null && !url.isBlank()) {
            return;
        }
        String message = "Embedding 地址为空（rag.embedding.base-url / RAG_EMBEDDING_BASE_URL），文档上传与向量化将不可用";
        if (props.getStartupCheck().isFailOnEmbeddingMissing()) {
            throw new IllegalStateException("[deploy] " + message + "（fail-on-embedding-missing=true）");
        }
        log.warn("[deploy] {}", message);
    }

    private String summary() {
        StringBuilder sb = new StringBuilder();
        for (ProbeResult r : results) {
            if (!r.up()) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(r.name()).append("=").append(r.detail());
            }
        }
        return sb.length() == 0 ? "all dependencies UP" : sb.toString();
    }
}
