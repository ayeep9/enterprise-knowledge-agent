package com.rag.agent.engine;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 双引擎独立埋点 AgentEngineMetrics（P26 门禁⑦：metrics 区分引擎类型）
 * ----------------------------------------------------------------------------
 * 指标：
 *   - rag_agent_engine_runs_total{agent_engine,result}   请求数（result=success/failure）
 *   - rag_agent_engine_latency{agent_engine}             耗时分布
 *   - 内存视图 snapshot() 供 /api/agent/engine 健康自检读取（无 MeterRegistry 也可用）。
 * 约束：不改变 P25 诊断告警既有指标采集规则，仅新增独立 meter。
 */
@Component
public class AgentEngineMetrics {

    private static final String METRIC_RUNS = "rag_agent_engine_runs_total";
    private static final String METRIC_LATENCY = "rag_agent_engine_latency";

    private final MeterRegistry meterRegistry;
    private final Map<String, AtomicLong> runs = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> failures = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> latencyTotalMs = new ConcurrentHashMap<>();

    public AgentEngineMetrics(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
    }

    /**
     * 记录一次引擎执行。
     *
     * @param engine    引擎标识
     * @param latencyMs 耗时
     * @param success   是否成功
     */
    public void recordRun(String engine, long latencyMs, boolean success) {
        String key = engine == null ? "unknown" : engine;
        runs.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
        latencyTotalMs.computeIfAbsent(key, k -> new AtomicLong()).addAndGet(Math.max(0, latencyMs));
        if (!success) {
            failures.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
        }
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_RUNS, "agent_engine", key,
                    "result", success ? "success" : "failure").increment();
            meterRegistry.timer(METRIC_LATENCY, "agent_engine", key)
                    .record(Duration.ofMillis(Math.max(0, latencyMs)));
        }
    }

    /**
     * 内存聚合快照（引擎健康检查/回归脚本读取）。
     *
     * @return {engine: {runs, failures, avgLatencyMs}}
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        runs.forEach((engine, count) -> {
            long total = count.get();
            long fail = failures.getOrDefault(engine, new AtomicLong()).get();
            long lat = latencyTotalMs.getOrDefault(engine, new AtomicLong()).get();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("runs", total);
            item.put("failures", fail);
            item.put("avgLatencyMs", total == 0 ? 0 : lat / total);
            out.put(engine, item);
        });
        return out;
    }
}
