package com.rag.agent.modelpool;

/**
 * ============================================================================
 * 路由决策 RouteDecision（P28：一次模型选择的不可变结果）
 * ============================================================================
 *
 * @param engine     引擎名
 * @param modelId    选中的模型 id
 * @param provider   提供方
 * @param endpoint   模型端点配置（routed=false 时为空）
 * @param status     路由状态：ok/sticky/manual/fallback/degraded/disabled/default
 * @param reason     决策原因（审计/排障）
 * @param routed     true = 走模型池；false = 沿用原有单模型直连
 */
public record RouteDecision(String engine, String modelId, String provider,
                            ModelPoolProperties.ModelEndpoint endpoint,
                            String status, String reason, boolean routed) {

    /**
     * 未走模型池（关闭路由或该引擎未配置模型池）。
     *
     * @param engine 引擎
     * @param status disabled / default
     * @param reason 原因
     * @return 直连决策
     */
    public static RouteDecision passthrough(String engine, String status, String reason) {
        return new RouteDecision(engine, null, null, null, status, reason, false);
    }

    /**
     * 是否可用（有具体端点）。
     *
     * @return true = 可按该决策调用模型
     */
    public boolean usable() {
        return routed && endpoint != null;
    }
}
