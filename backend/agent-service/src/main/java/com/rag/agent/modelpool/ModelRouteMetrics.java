package com.rag.agent.modelpool;

import com.rag.common.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * ============================================================================
 * 模型维度指标 ModelRouteMetrics（P28 交付物 4，复用 P27 Micrometer 体系）
 * ----------------------------------------------------------------------------
 * 指标（Micrometer → Prometheus）：
 *   rag.model.route            → rag_model_route_total{model_id,model_provider,engine_mode,route_status}
 *   rag.model.call.duration    → rag_model_call_duration_seconds{model_id,engine_mode}
 *   rag.model.circuit.state    → rag_model_circuit_state{model_id,engine_mode}（0 闭 / 1 半开 / 2 开）
 * 与 P27 的 rag_agent_* 指标名不重叠，避免同一请求重复计数（门禁⑤）。
 * ============================================================================
 */
@Slf4j
@Component
public class ModelRouteMetrics {

    /** 路由决策计数。 */
    public static final String METRIC_ROUTE = "rag.model.route";

    /** 模型调用耗时直方图。 */
    public static final String METRIC_CALL = "rag.model.call.duration";

    /** 熔断状态 Gauge。 */
    public static final String METRIC_CIRCUIT = "rag.model.circuit.state";

    /** 模型调用结果计数（成功/失败分开，便于算模型错误率）。 */
    public static final String METRIC_CALL_TOTAL = "rag.model.call";

    /** 模型健康 Gauge（1=UP/UNKNOWN，0=DOWN）。 */
    public static final String METRIC_HEALTH = "rag.model.health";

    /** 标签：模型 id（Prometheus 侧 model_id）。 */
    public static final String TAG_MODEL_ID = "model-id";

    /** 标签：模型提供方（model_provider）。 */
    public static final String TAG_MODEL_PROVIDER = "model-provider";

    /** 标签：引擎（engine_mode）。 */
    public static final String TAG_ENGINE_MODE = "engine-mode";

    /** 标签：路由状态（route_status：ok/sticky/fallback/degraded/manual/disabled/default）。 */
    public static final String TAG_ROUTE_STATUS = "route-status";

    /** P30 租户标签（计数/耗时按租户分桶；Gauge 仍是全局单实例，避免重复注册）。 */
    public static final String TAG_TENANT = "tenant";

    private final ObjectProvider<MeterRegistry> registryProvider;

    /** 已注册 Gauge 的 key，防重复注册。 */
    private final java.util.Set<String> gaugeKeys = ConcurrentHashMap.newKeySet();

    /** 已注册健康 Gauge 的 key。 */
    private final java.util.Set<String> healthGaugeKeys = ConcurrentHashMap.newKeySet();

    /**
     * 健康 Gauge 值提供者的强引用缓存。
     * Micrometer 的 Gauge 只对 object 持弱引用，若 lambda 不被外部持有会被 GC，
     * 导致导出值为 NaN；此处用长生命周期 Map 保活（P28 门禁⑤ 实测修复）。
     */
    private final java.util.Map<String, java.util.function.Supplier<Double>> healthSuppliers =
            new ConcurrentHashMap<>();

    public ModelRouteMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this.registryProvider = registryProvider;
    }

    /**
     * 记录一次路由决策。
     *
     * @param engine    引擎
     * @param modelId   模型
     * @param provider  提供方
     * @param routeStatus 路由状态
     */
    public void recordRoute(String engine, String modelId, String provider, String routeStatus) {
        MeterRegistry registry = registryProvider.getIfAvailable();
        if (registry == null) {
            return;
        }
        try {
            registry.counter(METRIC_ROUTE,
                    TAG_MODEL_ID, nullSafe(modelId),
                    TAG_MODEL_PROVIDER, nullSafe(provider),
                    TAG_ENGINE_MODE, nullSafe(engine),
                    TAG_ROUTE_STATUS, nullSafe(routeStatus),
                    TAG_TENANT, tenant()).increment();
        } catch (Exception e) {
            log.debug("[ModelRoute] 路由指标记录失败: {}", e.getMessage());
        }
    }

    /**
     * 记录一次模型调用耗时与结果。
     *
     * @param engine  引擎
     * @param modelId 模型
     * @param success 是否成功
     * @param durationMs 耗时毫秒
     */
    public void recordCall(String engine, String modelId, boolean success, long durationMs) {
        MeterRegistry registry = registryProvider.getIfAvailable();
        if (registry == null) {
            return;
        }
        try {
            Timer.builder(METRIC_CALL)
                    .tags(TAG_MODEL_ID, nullSafe(modelId), TAG_ENGINE_MODE, nullSafe(engine), TAG_TENANT, tenant())
                    .publishPercentileHistogram()
                    .register(registry)
                    .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
            registry.counter(METRIC_CALL_TOTAL,
                    TAG_MODEL_ID, nullSafe(modelId),
                    TAG_ENGINE_MODE, nullSafe(engine),
                    "outcome", success ? "success" : "failure",
                    TAG_TENANT, tenant()).increment();
        } catch (Exception e) {
            log.debug("[ModelRoute] 调用指标记录失败: {}", e.getMessage());
        }
    }

    /**
     * 注册/刷新熔断状态 Gauge（幂等）。
     *
     * @param engine    引擎
     * @param modelId   模型
     * @param breaker   熔断器
     */
    public void registerCircuitGauge(String engine, String modelId, ModelCircuitBreaker breaker) {
        MeterRegistry registry = registryProvider.getIfAvailable();
        if (registry == null || engine == null || modelId == null) {
            return;
        }
        String key = engine + "|" + modelId;
        if (!gaugeKeys.add(key)) {
            return;
        }
        try {
            Tags tags = Tags.of(TAG_MODEL_ID, modelId, TAG_ENGINE_MODE, engine);
            registry.gauge(METRIC_CIRCUIT, tags, breaker, b -> (double) b.stateCode(engine, modelId));
        } catch (Exception e) {
            log.debug("[ModelRoute] 熔断 Gauge 注册失败: {}", e.getMessage());
        }
    }

    /**
     * 注册/刷新模型健康 Gauge（幂等；1=健康/未知，0=DOWN）。
     *
     * @param engine   引擎
     * @param modelId  模型
     * @param healthy  健康值提供者
     */
    public void registerHealthGauge(String engine, String modelId, java.util.function.Supplier<Double> healthy) {
        MeterRegistry registry = registryProvider.getIfAvailable();
        if (registry == null || engine == null || modelId == null) {
            return;
        }
        String key = engine + "|" + modelId;
        if (!healthGaugeKeys.add(key)) {
            return;
        }
        healthSuppliers.put(key, healthy);
        try {
            Tags tags = Tags.of(TAG_MODEL_ID, modelId, TAG_ENGINE_MODE, engine);
            registry.gauge(METRIC_HEALTH, tags, healthy, java.util.function.Supplier::get);
        } catch (Exception e) {
            log.debug("[ModelRoute] 健康 Gauge 注册失败: {}", e.getMessage());
        }
    }

    private String nullSafe(String v) {
        return v == null || v.isBlank() ? "unknown" : v;
    }

    /** P30：当前租户（无上下文回退默认租户）。 */
    private String tenant() {
        return TenantContext.currentTenant();
    }
}