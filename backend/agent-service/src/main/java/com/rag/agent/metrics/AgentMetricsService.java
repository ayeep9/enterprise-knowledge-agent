package com.rag.agent.metrics;

import com.rag.common.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ============================================================================
 * 双引擎指标服务 AgentMetricsService（P27 交付物 1）
 * ----------------------------------------------------------------------------
 * 设计要点：
 *   1. 统一封装计数器/计时器/直方图：切面只调用本类，不直接碰 MeterRegistry；
 *      后续框架升级（Micrometer 2.x / OTel）只改本类适配层（硬约束 6）。
 *   2. 指标名以 rag.agent. 前缀独立命名，不复用 P26 AgentEngineMetrics 的
 *      rag_agent_engine_* 名称，避免同一请求被统计两次（门禁④ 无重复计数）。
 *   3. engine-mode / tool-name / approval-status / snapshot-status 为统一标签
 *      （Prometheus 侧自动转为 engine_mode / tool_name / approval_status /
 *      snapshot_status，连字符变下划线）。
 *   4. rag.agent.metrics.enabled=false 时直接 return：不注册 meter、不记窗口样本，
 *      切面也在入口短路，关闭态零埋点零分配（硬约束 4）。
 *   5. 另维护每个引擎的内存滑动窗口（时间戳/耗时/成功），供告警评估器判定
 *      错误率与 P95；窗口数据仅内存、不落库。
 * ============================================================================
 */
@Slf4j
@Service
public class AgentMetricsService {

    /** 引擎调用计数：rag_agent_run_total{engine_mode,mode,outcome}。 */
    public static final String METRIC_RUN = "rag.agent.run";

    /** 引擎耗时直方图：rag_agent_run_duration_seconds{engine_mode,mode}。 */
    public static final String METRIC_RUN_DURATION = "rag.agent.run.duration";

    /** 工具调用计数：rag_agent_tool_calls_total{tool_name,engine_mode,outcome}。 */
    public static final String METRIC_TOOL_CALLS = "rag.agent.tool.calls";

    /** 工具耗时直方图：rag_agent_tool_duration_seconds{tool_name,engine_mode}。 */
    public static final String METRIC_TOOL_DURATION = "rag.agent.tool.duration";

    /** P30 工具错误计数：rag_agent_tool_error_total{tool_name,engine_mode,tenant,space,error_type}。 */
    public static final String METRIC_TOOL_ERRORS = "rag.agent.tool.errors";

    /** 审批计数：rag_agent_approval_total{approval_status}。 */
    public static final String METRIC_APPROVAL = "rag.agent.approval";

    /** 快照计数：rag_agent_snapshot_total{snapshot_status}。 */
    public static final String METRIC_SNAPSHOT = "rag.agent.snapshot";

    /** 引擎切换计数：rag_agent_engine_switch_total{from_engine,to_engine}。 */
    public static final String METRIC_ENGINE_SWITCH = "rag.agent.engine.switch";

    /** 引擎标签（双引擎核心隔离维度）。 */
    public static final String TAG_ENGINE_MODE = "engine-mode";
    /** 工具标签。 */
    public static final String TAG_TOOL_NAME = "tool-name";
    /** 审批状态标签。 */
    public static final String TAG_APPROVAL_STATUS = "approval-status";
    /** 快照状态标签。 */
    public static final String TAG_SNAPSHOT_STATUS = "snapshot-status";

    /** P30 租户标签：所有 P27 指标自动带上 tenant_id，按租户分桶。 */
    public static final String TAG_TENANT = "tenant";

    /** P30 空间标签：知识库空间（工具入参里取 spaceId/kbId，缺失为 unknown）。 */
    public static final String TAG_SPACE = "space";

    /** P30 错误类型标签。 */
    public static final String TAG_ERROR_TYPE = "error-type";

    /** 单引擎窗口样本上限（防内存膨胀；超出丢最旧）。 */
    private static final int MAX_WINDOW_SAMPLES = 5000;

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final AgentMetricsSettings settings;

    /** engine → 窗口样本（按到达顺序）。 */
    private final Map<String, Deque<Sample>> windows = new ConcurrentHashMap<>();

    /** 最近一次实际执行的引擎（引擎切换计数/状态展示用）。 */
    private final AtomicReference<String> lastEngine = new AtomicReference<>();

    public AgentMetricsService(ObjectProvider<MeterRegistry> registryProvider,
                               AgentMetricsSettings settings) {
        this.registryProvider = registryProvider;
        this.settings = settings;
    }

    /** 指标是否开启（切面在入口短路用）。 */
    public boolean enabled() {
        return settings.enabled();
    }

    /**
     * 记录一次引擎执行（成功/失败都记，outcome 区分）。
     *
     * @param engine    实际执行引擎（spring-ai-alibaba / self-built）
     * @param mode      配置模式（engine-mode 原值，便于排查回退）
     * @param success   是否成功
     * @param latencyMs 耗时（毫秒）
     */
    public void recordRun(String engine, String mode, boolean success, long latencyMs) {
        if (!enabled()) {
            return;
        }
        String e = engine(engine);
        String m = mode == null || mode.isBlank() ? "unknown" : mode;
        long ms = Math.max(0L, latencyMs);
        String outcome = outcome(success);
        MeterRegistry registry = registry();
        if (registry != null) {
            try {
                registry.counter(METRIC_RUN, TAG_ENGINE_MODE, e, "mode", m, "outcome", outcome,
                        TAG_TENANT, tenant()).increment();
                registry.timer(METRIC_RUN_DURATION, TAG_ENGINE_MODE, e, "mode", m, TAG_TENANT, tenant())
                        .record(ms, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ex) {
                // 指标失败绝不影响业务（与 DiagnoseMetrics 同风格）
                log.debug("[AgentMetrics] 记录引擎指标失败: {}", ex.getMessage());
            }
        }
        window(e).addLast(new Sample(System.currentTimeMillis(), ms, success));
        trim(e);
        String previous = lastEngine.getAndSet(e);
        if (previous != null && !previous.equals(e)) {
            recordEngineSwitch(previous, e);
        }
    }

    /**
     * 记录一次工具调用（P30：带空间维度）。
     *
     * @param toolName  工具名（Tool#name）
     * @param engine    当前引擎（来自 MDC，未知时 unknown）
     * @param spaceId   知识库空间（未知时 unknown）
     * @param success   是否成功
     * @param latencyMs 耗时（毫秒）
     */
    public void recordTool(String toolName, String engine, String spaceId, boolean success, long latencyMs) {
        if (!enabled()) {
            return;
        }
        String tool = toolName == null || toolName.isBlank() ? "unknown" : toolName;
        String e = engine(engine);
        String space = space(spaceId);
        long ms = Math.max(0L, latencyMs);
        MeterRegistry registry = registry();
        if (registry != null) {
            try {
                registry.counter(METRIC_TOOL_CALLS, TAG_TOOL_NAME, tool, TAG_ENGINE_MODE, e,
                        "outcome", outcome(success), TAG_TENANT, tenant(), TAG_SPACE, space).increment();
                registry.timer(METRIC_TOOL_DURATION, TAG_TOOL_NAME, tool, TAG_ENGINE_MODE, e,
                        TAG_TENANT, tenant(), TAG_SPACE, space).record(ms, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ex) {
                log.debug("[AgentMetrics] 记录工具指标失败: {}", ex.getMessage());
            }
        }
    }

    /**
     * 记录一次工具调用失败的错误类型（P30：按工具/引擎/租户/空间/错误类型分桶）。
     *
     * @param toolName  工具名
     * @param engine    实际引擎
     * @param spaceId   知识库空间
     * @param errorType 错误类型（ToolErrorType#code 等）
     */
    public void recordToolError(String toolName, String engine, String spaceId, String errorType) {
        if (!enabled()) {
            return;
        }
        String tool = toolName == null || toolName.isBlank() ? "unknown" : toolName;
        String type = errorType == null || errorType.isBlank() ? "unknown" : errorType;
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        try {
            registry.counter(METRIC_TOOL_ERRORS, TAG_TOOL_NAME, tool, TAG_ENGINE_MODE, engine(engine),
                    TAG_ERROR_TYPE, type, TAG_TENANT, tenant(), TAG_SPACE, space(spaceId)).increment();
        } catch (RuntimeException ex) {
            log.debug("[AgentMetrics] 记录工具错误指标失败: {}", ex.getMessage());
        }
    }

    /**
     * 记录一次工具调用（旧签名，等价于空间 unknown）。
     *
     * @param toolName  工具名
     * @param engine    当前引擎
     * @param success   是否成功
     * @param latencyMs 耗时（毫秒）
     */
    public void recordTool(String toolName, String engine, boolean success, long latencyMs) {
        recordTool(toolName, engine, "unknown", success, latencyMs);
    }

    /**
     * 记录审批节点（created / approved / rejected / error）。
     *
     * @param status 审批状态
     */
    public void recordApproval(String status) {
        if (!enabled()) {
            return;
        }
        String s = normalize(status, "unknown");
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        try {
            registry.counter(METRIC_APPROVAL, TAG_APPROVAL_STATUS, s, TAG_TENANT, tenant()).increment();
        } catch (RuntimeException ex) {
            log.debug("[AgentMetrics] 记录审批指标失败: {}", ex.getMessage());
        }
    }

    /**
     * 记录快照节点（pending / resumed / rejected）。
     *
     * @param status 快照状态
     */
    public void recordSnapshot(String status) {
        if (!enabled()) {
            return;
        }
        String s = normalize(status, "unknown");
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        try {
            registry.counter(METRIC_SNAPSHOT, TAG_SNAPSHOT_STATUS, s, TAG_TENANT, tenant()).increment();
        } catch (RuntimeException ex) {
            log.debug("[AgentMetrics] 记录快照指标失败: {}", ex.getMessage());
        }
    }

    /**
     * 记录一次引擎切换（连续两次实际执行引擎不同时由 recordRun 触发）。
     *
     * @param fromEngine 上一个引擎
     * @param toEngine   当前引擎
     */
    public void recordEngineSwitch(String fromEngine, String toEngine) {
        if (!enabled()) {
            return;
        }
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        try {
            registry.counter(METRIC_ENGINE_SWITCH, "from-engine", engine(fromEngine),
                    "to-engine", engine(toEngine), TAG_TENANT, tenant()).increment();
        } catch (RuntimeException ex) {
            log.debug("[AgentMetrics] 记录引擎切换指标失败: {}", ex.getMessage());
        }
    }

    /** 最近一次实际执行引擎（无样本时返回 null）。 */
    public String lastEngine() {
        return lastEngine.get();
    }

    /**
     * 每个引擎的窗口统计（告警评估器读取）。
     *
     * @return engine → WindowStat（按引擎名排序稳定输出）
     */
    public Map<String, WindowStat> windowStats() {
        long now = System.currentTimeMillis();
        long cutoff = now - settings.windowSeconds() * 1000L;
        Map<String, WindowStat> result = new LinkedHashMap<>();
        List<String> engines = new ArrayList<>(windows.keySet());
        Collections.sort(engines);
        for (String engine : engines) {
            Deque<Sample> deque = windows.get(engine);
            if (deque == null) {
                continue;
            }
            List<Sample> snapshot = new ArrayList<>();
            synchronized (deque) {
                while (!deque.isEmpty() && deque.peekFirst().timestamp() < cutoff) {
                    deque.pollFirst();
                }
                snapshot.addAll(deque);
            }
            if (snapshot.isEmpty()) {
                continue;
            }
            long total = 0L;
            int failures = 0;
            long[] latencies = new long[snapshot.size()];
            for (int i = 0; i < snapshot.size(); i++) {
                Sample s = snapshot.get(i);
                latencies[i] = s.latencyMs();
                total += s.latencyMs();
                if (!s.success()) {
                    failures++;
                }
            }
            Arrays.sort(latencies);
            double errorRate = (double) failures / snapshot.size();
            long p95 = percentile95(latencies);
            long avg = Math.round((double) total / snapshot.size());
            result.put(engine, new WindowStat(engine, snapshot.size(), failures, errorRate,
                    p95, avg, settings.windowSeconds()));
        }
        return result;
    }

    /**
     * 运行态快照（GET /internal/agent/engine 与运维排查用，不替代 Prometheus）。
     *
     * @return enabled / windowSeconds / activeEngine / engines 统计
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled());
        m.put("windowSeconds", settings.windowSeconds());
        m.put("activeEngine", lastEngine());
        Map<String, Object> engines = new LinkedHashMap<>();
        windowStats().forEach((engine, stat) -> engines.put(engine, stat.toMap()));
        m.put("engines", engines);
        return m;
    }

    /** 第 95 百分位（nearest-rank，n>=1）。 */
    private long percentile95(long[] sortedLatencies) {
        int n = sortedLatencies.length;
        if (n == 0) {
            return 0L;
        }
        int index = (int) Math.ceil(n * 0.95d) - 1;
        index = Math.max(0, Math.min(n - 1, index));
        return sortedLatencies[index];
    }

    /** 取窗口（不存在则创建）。 */
    private Deque<Sample> window(String engine) {
        return windows.computeIfAbsent(engine, k -> new ArrayDeque<>());
    }

    /** 窗口裁剪（时间窗由 windowStats 读取时裁剪，这里只控容量）。 */
    private void trim(String engine) {
        Deque<Sample> deque = windows.get(engine);
        if (deque == null) {
            return;
        }
        synchronized (deque) {
            while (deque.size() > MAX_WINDOW_SAMPLES) {
                deque.pollFirst();
            }
        }
    }

    /** 取 MeterRegistry（容器内无注册表时返回 null，指标降级为 no-op）。 */
    private MeterRegistry registry() {
        try {
            return registryProvider.getIfAvailable();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** P30：当前租户标签值（异步/无上下文场景回退默认租户）。 */
    public static String tenant() {
        return TenantContext.currentTenant();
    }

    /** 引擎名规范化（空值统一 unknown）。 */
    private static String engine(String raw) {
        return raw == null || raw.isBlank() ? "unknown" : raw;
    }

    /** 空间名规范化（空值统一 unknown）。 */
    private static String space(String raw) {
        return raw == null || raw.isBlank() ? "unknown" : raw;
    }

    /** outcome 标签值。 */
    private static String outcome(boolean success) {
        return success ? "success" : "failure";
    }

    /** 标签值规范化（小写、去空白）。 */
    private static String normalize(String raw, String defaultValue) {
        return raw == null || raw.isBlank() ? defaultValue : raw.trim().toLowerCase(Locale.ROOT);
    }

    /** 窗口样本（时间戳/耗时/成功）。 */
    private record Sample(long timestamp, long latencyMs, boolean success) {
    }

    /**
     * 单引擎窗口统计。
     *
     * @param engine        引擎
     * @param samples       样本数
     * @param failures      失败数
     * @param errorRate     错误率（0~1）
     * @param p95Ms         P95 延迟（毫秒）
     * @param avgMs         平均延迟（毫秒）
     * @param windowSeconds 窗口长度（秒）
     */
    public record WindowStat(String engine, int samples, int failures, double errorRate,
                             long p95Ms, long avgMs, long windowSeconds) {

        /** 转 Map（写工单 detail / 状态接口）。 */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("samples", samples);
            m.put("failures", failures);
            m.put("errorRate", round(errorRate));
            m.put("p95Ms", p95Ms);
            m.put("avgMs", avgMs);
            m.put("windowSeconds", windowSeconds);
            return m;
        }

        /** 保留 4 位小数。 */
        public static double round(double value) {
            return Math.round(value * 10000d) / 10000d;
        }
    }
}
