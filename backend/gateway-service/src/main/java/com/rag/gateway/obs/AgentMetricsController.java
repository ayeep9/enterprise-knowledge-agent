package com.rag.gateway.obs;

import com.rag.agent.metrics.AgentMetricsService;
import com.rag.agent.metrics.AgentMetricsSettings;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ============================================================================
 * 双引擎指标运维接口 AgentMetricsController（/internal/agent/metrics/**）
 * ----------------------------------------------------------------------------
 * 鉴权：InternalAuthFilter 统一校验 X-Internal-Token（默认 rag-internal-2026）；
 *      UserContextFilter 已把 /internal/agent/metrics/ 加入白名单，仅凭内部 token 访问。
 * 三个入口：
 *   GET  /internal/agent/metrics          指标开关/阈值/窗口统计（运维与门禁取证）
 *   POST /internal/agent/metrics/evaluate 立即执行一轮告警评估（免等调度周期）
 *   POST /internal/agent/metrics/alerts   Alertmanager webhook：firing 告警直接开 P25 工单
 * 对外业务契约无改动：本控制器只读指标与写告警工单，不触碰聊天/SSE。
 * ============================================================================
 */
@Slf4j
@RestController
@RequestMapping("/internal/agent/metrics")
public class AgentMetricsController {

    private final AgentMetricsService metrics;

    private final AgentMetricsSettings settings;

    private final AgentMetricsAlertEvaluator evaluator;

    public AgentMetricsController(AgentMetricsService metrics, AgentMetricsSettings settings,
                                  AgentMetricsAlertEvaluator evaluator) {
        this.metrics = metrics;
        this.settings = settings;
        this.evaluator = evaluator;
    }

    /**
     * 指标状态（开关 + 阈值 + 每引擎窗口统计）。
     *
     * @return 状态视图
     */
    @GetMapping
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", settings.enabled());
        m.put("alertEnabled", settings.alertEnabled());
        m.put("windowSeconds", settings.windowSeconds());
        m.put("minSamples", settings.minSamples());
        m.put("errorRateThreshold", settings.errorRateThreshold());
        m.put("p95ThresholdMs", settings.p95ThresholdMs());
        m.put("dashboardUrl", settings.dashboardUrl());
        m.put("metrics", metrics.snapshot());
        return m;
    }

    /**
     * 立即评估一轮（门禁⑥ 取证 / 运维演练；正常由调度器周期执行）。
     *
     * @return 评估后的窗口统计与提示
     */
    @PostMapping("/evaluate")
    public Map<String, Object> evaluateNow() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("evaluatedAt", System.currentTimeMillis());
        m.put("alertEnabled", settings.alertEnabled());
        m.put("metrics", metrics.snapshot());
        try {
            evaluator.evaluate();
            m.put("result", "ok");
        } catch (RuntimeException e) {
            m.put("result", "failed");
            m.put("error", e.getMessage());
        }
        return m;
    }

    /**
     * Alertmanager webhook（Prometheus 告警规则 deploy/observability/prometheus/rag-agent-alerts.yml）。
     * 载荷：{"alerts":[{"status":"firing","labels":{...},"annotations":{...},"value":"0.42"}]}
     *
     * @param payload Alertmanager 标准载荷
     * @return 每条 firing 告警的开单结果
     */
    @PostMapping("/alerts")
    public Map<String, Object> alerts(@RequestBody(required = false) Map<String, Object> payload) {
        Map<String, Object> response = new LinkedHashMap<>();
        List<Map<String, Object>> handled = new ArrayList<>();
        if (payload == null || !(payload.get("alerts") instanceof List<?> alerts)) {
            response.put("handled", handled);
            response.put("note", "空载荷或缺少 alerts 数组");
            return response;
        }
        for (Object item : alerts) {
            if (!(item instanceof Map<?, ?> alert)) {
                continue;
            }
            Object statusValue = alert.get("status");
            String status = statusValue == null ? "" : statusValue.toString();
            if (!"firing".equalsIgnoreCase(status)) {
                continue;
            }
            Map<?, ?> labels = alert.get("labels") instanceof Map<?, ?> l ? l : Map.of();
            Map<?, ?> annotations = alert.get("annotations") instanceof Map<?, ?> a ? a : Map.of();
            String alertName = str(labels.get("alertname"));
            String engine = firstNonBlank(str(labels.get("engine")), str(labels.get("engine_mode")),
                    str(labels.get("engine-mode")), "unknown");
            String rule = alertName.toUpperCase(Locale.ROOT).contains("P95")
                    ? AgentMetricsAlertEvaluator.RULE_P95_LATENCY
                    : AgentMetricsAlertEvaluator.RULE_ERROR_RATE;
            double value = parseDouble(alert.get("value"), 1d);
            String detail = "[Prometheus告警] " + firstNonBlank(alertName, rule)
                    + " engine=" + engine + " value=" + value
                    + (annotations.get("summary") == null ? "" : "；" + annotations.get("summary"));
            Map<String, Object> result = evaluator.ingestAlert(engine, rule, value, detail);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("alertName", alertName);
            row.put("engine", engine);
            row.put("rule", rule);
            row.put("result", result);
            handled.add(row);
        }
        response.put("handled", handled);
        return response;
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static double parseDouble(Object value, double defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(value.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
