package com.rag.agent.modelpool;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 路由拦截器 ModelRouteInterceptor（P28 交付物 5：桥接层模型替换 + 链路标签）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 在每次模型调用前解析 {@link RouteDecision}（SpringAI ChatModel / 自研 ModelGateway 共用）；
 *   2. 写 MDC：model-id、model-provider、route-status，供日志与 trace 检索（门禁⑤）；
 *   3. 记录路由计数（rag_model_route_total）；
 *   4. 维护用户/会话/空间路由上下文（不在 AgentFacade 签名上做任何改动）。
 * ============================================================================
 */
@Slf4j
@Component
public class ModelRouteInterceptor {

    /** MDC：模型 id。 */
    public static final String MDC_MODEL_ID = "model-id";
    /** MDC：模型提供方。 */
    public static final String MDC_MODEL_PROVIDER = "model-provider";
    /** MDC：路由状态。 */
    public static final String MDC_ROUTE_STATUS = "route-status";

    private final ModelRouteService routeService;

    private final ModelRouteMetrics metrics;

    private final ModelCircuitBreaker breaker;

    public ModelRouteInterceptor(ModelRouteService routeService, ModelRouteMetrics metrics,
                                 ModelCircuitBreaker breaker) {
        this.routeService = routeService;
        this.metrics = metrics;
        this.breaker = breaker;
    }

    /**
     * 解析路由并打标（调用模型前）。
     *
     * @param engine 引擎名
     * @return 路由决策
     */
    public RouteDecision begin(String engine) {
        RouteDecision decision = routeService.decide(engine);
        apply(decision);
        return decision;
    }

    /**
     * 主模型失败后解析备用路由并打标。
     *
     * @param engine         引擎
     * @param excludeModelId 已失败模型
     * @return 备用决策；无可用返回 null
     */
    public RouteDecision fallback(String engine, String excludeModelId) {
        RouteDecision decision = routeService.decideFallback(engine, excludeModelId);
        if (decision != null) {
            apply(decision);
        }
        return decision;
    }

    /**
     * 写 MDC + 路由指标（幂等，可多次调用）。
     *
     * @param decision 决策
     */
    public void apply(RouteDecision decision) {
        if (decision == null) {
            return;
        }
        if (decision.routed()) {
            MDC.put(MDC_MODEL_ID, decision.modelId());
            MDC.put(MDC_MODEL_PROVIDER, decision.provider() == null ? "unknown" : decision.provider());
            MDC.put(MDC_ROUTE_STATUS, decision.status());
            metrics.registerCircuitGauge(decision.engine(), decision.modelId(), breaker);
        } else {
            MDC.remove(MDC_MODEL_ID);
            MDC.remove(MDC_MODEL_PROVIDER);
            MDC.put(MDC_ROUTE_STATUS, decision.status());
        }
        metrics.recordRoute(decision.engine(), decision.modelId(), decision.provider(), decision.status());
    }

    /** 清理模型相关 MDC（请求结束）。 */
    public void clear() {
        MDC.remove(MDC_MODEL_ID);
        MDC.remove(MDC_MODEL_PROVIDER);
        MDC.remove(MDC_ROUTE_STATUS);
    }
}
