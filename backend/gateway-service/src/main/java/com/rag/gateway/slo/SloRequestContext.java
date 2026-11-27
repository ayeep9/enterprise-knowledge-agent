package com.rag.gateway.slo;

import lombok.Data;

/**
 * ============================================================================
 * SLO 请求上下文 SloRequestContext（P31）
 * ----------------------------------------------------------------------------
 * 由 SloGatewayFilter 在请求进入时创建并挂到 request attribute，
 * ChatController 在拿到回答后补齐 engine/model/breach 等字段，
 * Filter 在 finally 统一记账（窗口统计、指标、慢采样），职责单一。
 * ============================================================================
 */
@Data
public class SloRequestContext {

    /** request attribute 键。 */
    public static final String ATTR = "rag.slo.request.context";

    /** 请求开始时间（纳秒）。 */
    private final long startNanos = System.nanoTime();

    /** 租户。 */
    private String tenantId;

    /** 用户。 */
    private String userId;

    /** 链路 ID（MDC traceId）。 */
    private String traceId;

    /** 知识库/空间（可空）。 */
    private String kbId;

    /** 用户问题（chat 专用）。 */
    private String query;

    /** 优先级：0 平台运维 / 1 租户管理员 / 2 普通用户。 */
    private int priority = 2;

    /** 实际执行池（normal / slow / direct）。 */
    private String pool;

    /** 实际执行线程名。 */
    private String threadName;

    /** 是否按慢请求历史路由到慢池。 */
    private boolean slow;

    /** 是否命中热点。 */
    private boolean hotkey;

    /** 是否走热点缓存旁路。 */
    private boolean bypass;

    /** 违规原因（逗号分隔）。 */
    private String breach = "";

    /** 引擎模式（回答后回填）。 */
    private String engineMode;

    /** 模型 ID（回答后回填）。 */
    private String modelId;

    /** HTTP 状态。 */
    private int statusCode = 200;

    /** 异常类型。 */
    private String errorType;

    /** 耗时（毫秒）。 */
    public long elapsedMs() {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** 追加违规原因（去重）。 */
    public void addBreach(String reason) {
        if (reason == null || reason.isBlank()) {
            return;
        }
        if (breach == null || breach.isBlank()) {
            breach = reason;
        } else if (!breach.contains(reason)) {
            breach = breach + "," + reason;
        }
    }
}
