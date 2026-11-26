package com.rag.agent.modelpool;

import com.rag.common.config.LlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * 模型池注册表 ModelPoolRegistry（P28 交付物 1）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 模型健康状态缓存 + 周期探测（GET {base-url}/models，默认 30s，可热配）；
 *   2. 运维手动切流覆盖（内存级，重启失效，审计落库）；
 *   3. 对外提供模型池 + 健康 + 熔断 + 权重的统一视图（/internal/model-pool/list）。
 * 说明：熔断状态由 {@link ModelCircuitBreaker} 维护，本类只做健康与人工覆盖，
 * 避免两个状态机互相污染。
 * ============================================================================
 */
@Slf4j
@Component
@EnableScheduling
public class ModelPoolRegistry {

    /** 健康状态：未知（未探测/探测未执行）。 */
    public static final String HEALTH_UNKNOWN = "UNKNOWN";
    /** 健康状态：可用。 */
    public static final String HEALTH_UP = "UP";
    /** 健康状态：探测失败。 */
    public static final String HEALTH_DOWN = "DOWN";

    private final ModelRouteSettings settings;

    private final ModelCircuitBreaker breaker;

    private final ModelRouteAuditService auditService;

    private final LlmProperties llmProperties;

    private final ModelRouteMetrics metrics;

    /** engine|modelId → 健康状态。 */
    private final Map<String, Health> healthMap = new ConcurrentHashMap<>();

    /** engine → 手动指定模型 id。 */
    private final Map<String, String> manualOverrides = new ConcurrentHashMap<>();

    /** 上次探测时间（毫秒）。 */
    private volatile long lastProbeAt;

    /** 探测用 HttpClient（连接超时 3s）。 */
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public ModelPoolRegistry(ModelRouteSettings settings, ModelCircuitBreaker breaker,
                             ModelRouteAuditService auditService, LlmProperties llmProperties,
                             ModelRouteMetrics metrics) {
        this.settings = settings;
        this.breaker = breaker;
        this.auditService = auditService;
        this.llmProperties = llmProperties;
        this.metrics = metrics;
    }

    /**
     * 手动切流（运维接口）。
     *
     * @param engine   引擎
     * @param modelId  目标模型；空串/null 表示清除手动覆盖
     * @param operator 操作人
     * @param reason   原因
     * @return {changed, engine, modelId, previous}
     */
    public Map<String, Object> manualSwitch(String engine, String modelId, String operator, String reason) {
        String previous = manualOverrides.get(engine);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", engine);
        if (modelId == null || modelId.isBlank()) {
            manualOverrides.remove(engine);
            out.put("changed", previous != null);
            out.put("modelId", null);
            out.put("previous", previous);
            auditService.record(ModelRouteAuditService.MANUAL_SWITCH, engine, previous,
                    "清除手动切流 operator=" + operator + " reason=" + reason, null);
            return out;
        }
        ModelPoolProperties.ModelEndpoint ep = endpoint(engine, modelId);
        if (ep == null) {
            out.put("changed", false);
            out.put("error", "模型不在该引擎模型池中：" + modelId);
            return out;
        }
        manualOverrides.put(engine, modelId);
        out.put("changed", !modelId.equals(previous));
        out.put("modelId", modelId);
        out.put("previous", previous);
        auditService.record(ModelRouteAuditService.MANUAL_SWITCH, engine, modelId,
                "手动切流 operator=" + operator + " reason=" + reason + " previous=" + previous, null);
        log.warn("[ModelPool] 手动切流 engine={} model={} operator={} reason={}", engine, modelId, operator, reason);
        return out;
    }

    /**
     * 当前手动覆盖。
     *
     * @param engine 引擎
     * @return 模型 id；无覆盖返回 null
     */
    public String manualOverride(String engine) {
        return manualOverrides.get(engine);
    }

    /**
     * 模型是否可用（非 DOWN）。
     *
     * @param engine  引擎
     * @param modelId 模型
     * @return true = 可用
     */
    public boolean isAvailable(String engine, String modelId) {
        Health h = healthMap.get(engine + "|" + modelId);
        return h == null || !HEALTH_DOWN.equals(h.status);
    }

    /**
     * 按 id 查端点。
     *
     * @param engine  引擎
     * @param modelId 模型
     * @return 端点；不存在返回 null
     */
    public ModelPoolProperties.ModelEndpoint endpoint(String engine, String modelId) {
        for (ModelPoolProperties.ModelEndpoint ep : settings.pool(engine)) {
            if (modelId != null && modelId.equals(ep.getId())) {
                return ep;
            }
        }
        return null;
    }

    /**
     * 模型池全量视图。
     *
     * @return {enabled, healthIntervalSeconds, lastProbeAt, manual, pools{engine:[...]}, sticky}
     */
    public Map<String, Object> describe() {
        ModelPoolProperties conf = settings.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", conf.isEnabled());
        out.put("healthIntervalSeconds", settings.healthIntervalSeconds());
        out.put("lastProbeAt", lastProbeAt == 0 ? null : lastProbeAt);
        out.put("manual", new LinkedHashMap<>(manualOverrides));
        Map<String, Object> pools = new LinkedHashMap<>();
        if (conf.getPools() != null) {
            for (Map.Entry<String, List<ModelPoolProperties.ModelEndpoint>> e : conf.getPools().entrySet()) {
                List<Map<String, Object>> list = new ArrayList<>();
                for (ModelPoolProperties.ModelEndpoint ep : e.getValue()) {
                    list.add(view(e.getKey(), ep));
                }
                pools.put(e.getKey(), list);
            }
        }
        out.put("pools", pools);
        out.put("sticky", conf.getSticky() == null ? List.of() : conf.getSticky());
        out.put("dashboardUrl", "/grafana/d/rag-agent-dual-engine");
        return out;
    }

    /** 单模型视图（含健康 + 熔断）。 */
    public Map<String, Object> view(String engine, ModelPoolProperties.ModelEndpoint ep) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("engine", engine);
        m.put("id", ep.getId());
        m.put("provider", ep.getProvider());
        m.put("model", ep.getModel() == null || ep.getModel().isBlank() ? llmProperties.getModel() : ep.getModel());
        m.put("baseUrl", ep.getBaseUrl() == null || ep.getBaseUrl().isBlank() ? llmProperties.getBaseUrl() : ep.getBaseUrl());
        m.put("weight", ep.getWeight());
        m.put("priority", ep.getPriority());
        m.put("tags", ep.getTags());
        Health h = healthMap.get(engine + "|" + ep.getId());
        m.put("health", h == null ? HEALTH_UNKNOWN : h.status);
        m.put("healthCheckedAt", h == null ? null : h.checkedAt);
        m.put("healthLatencyMs", h == null ? null : h.latencyMs);
        m.put("healthError", h == null ? null : h.error);
        m.put("circuit", breaker.snapshot(engine, ep.getId()));
        return m;
    }

    /**
     * 周期健康探测（每 5s 检查一次是否到期，周期由 health-interval-seconds 热配）。
     */
    @Scheduled(fixedDelay = 5000L, initialDelay = 10000L)
    public void probeIfDue() {
        ModelPoolProperties conf = settings.current();
        if (!conf.isEnabled() || conf.getPools() == null || conf.getPools().isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long intervalMs = settings.healthIntervalSeconds() * 1000L;
        if (now - lastProbeAt < intervalMs) {
            return;
        }
        lastProbeAt = now;
        for (Map.Entry<String, List<ModelPoolProperties.ModelEndpoint>> e : conf.getPools().entrySet()) {
            for (ModelPoolProperties.ModelEndpoint ep : e.getValue()) {
                if (!ep.isHealthCheck() || ep.getId() == null) {
                    continue;
                }
                probe(e.getKey(), ep);
            }
        }
    }

    /** 立即探测（运维接口/门禁验证用）。 */
    public void forceProbe() {
        lastProbeAt = 0L;
        probeIfDue();
    }

    /** 探测单个模型并更新健康状态（DOWN 迁移落审计）。 */
    private void probe(String engine, ModelPoolProperties.ModelEndpoint ep) {
        String base = ep.getBaseUrl() == null || ep.getBaseUrl().isBlank()
                ? llmProperties.getBaseUrl() : ep.getBaseUrl();
        String url = trimTrailingSlash(base) + "/models";
        long start = System.currentTimeMillis();
        String key = engine + "|" + ep.getId();
        String previous = healthMap.containsKey(key) ? healthMap.get(key).status : HEALTH_UNKNOWN;
        metrics.registerHealthGauge(engine, ep.getId(), () -> {
            Health cur = healthMap.get(key);
            return cur != null && HEALTH_DOWN.equals(cur.status) ? 0d : 1d;
        });
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            long cost = System.currentTimeMillis() - start;
            boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;
            healthMap.put(key, new Health(ok ? HEALTH_UP : HEALTH_DOWN, System.currentTimeMillis(), cost,
                    ok ? null : "HTTP " + resp.statusCode()));
            if (ok && HEALTH_DOWN.equals(previous)) {
                log.info("[ModelPool] 模型恢复健康 engine={} model={}", engine, ep.getId());
            } else if (!ok && !HEALTH_DOWN.equals(previous)) {
                auditService.record(ModelRouteAuditService.HEALTH_DOWN, engine, ep.getId(),
                        "健康探测失败 HTTP " + resp.statusCode() + " url=" + url, null);
            }
        } catch (Exception ex) {
            long cost = System.currentTimeMillis() - start;
            healthMap.put(key, new Health(HEALTH_DOWN, System.currentTimeMillis(), cost, ex.getMessage()));
            if (!HEALTH_DOWN.equals(previous)) {
                auditService.record(ModelRouteAuditService.HEALTH_DOWN, engine, ep.getId(),
                        "健康探测异常 " + ex.getClass().getSimpleName() + ": " + ex.getMessage(), null);
            }
        }
    }

    private String trimTrailingSlash(String s) {
        String v = s == null ? "" : s.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    /** 健康快照。 */
    private record Health(String status, long checkedAt, long latencyMs, String error) {
    }
}