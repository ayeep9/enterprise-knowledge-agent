package com.rag.gateway.slo;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;

import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * SLO 告警评估器 SloAlertEvaluator（P31 交付物 6，联动 P25 工单）
 * ----------------------------------------------------------------------------
 * 数据源：SloWindowStats 内存滑动窗口 + HotKeyDetector 热点清单 + 线程池水位，
 *        与 Prometheus 同源同口径，不反向依赖 Prometheus HTTP 查询。
 * 规则：
 *   SLO_P95_BREACH     租户/空间窗口 P95 超过该维度阈值
 *   SLO_ERROR_RATE     错误率超过阈值
 *   SLO_SLOW_RATIO     慢请求占比超过 slow-ratio-threshold
 *   SLO_HOTKEY_STORM   单租户热点数量达到熔断阈值
 *   SLO_POOL_SATURATION 正常池排队超过容量 80%
 * 落单：复用 P25 AlarmTicketService.createOrMerge（去噪合并/静默期/审计/推送），
 *      根因沿用 UNKNOWN（不新增 RootCauseType），规则名 SLO_ 前缀区分。
 * 边界：开关 rag.slo.alert-enabled=false 整轮跳过；任何异常只记日志不影响业务。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class SloAlertEvaluator {

    private static final Logger log = LoggerFactory.getLogger(SloAlertEvaluator.class);

    public static final String RULE_P95 = "SLO_P95_BREACH";

    public static final String RULE_ERROR_RATE = "SLO_ERROR_RATE";

    public static final String RULE_SLOW_RATIO = "SLO_SLOW_RATIO";

    public static final String RULE_HOTKEY_STORM = "SLO_HOTKEY_STORM";

    public static final String RULE_POOL_SATURATION = "SLO_POOL_SATURATION";

    private final SloProperties properties;

    private final SloWindowStats windowStats;

    private final SloRuleEvaluator evaluator;

    private final HotKeyDetector hotKeyDetector;

    private final SloThreadPoolManager poolManager;

    private final ObjectProvider<AlarmTicketService> ticketService;

    private final Map<String, Long> lastAlertAt = new ConcurrentHashMap<>();

    /** 周期评估（开关与阈值实时读取；interval 用 fixedDelay 字符串，改配置需重启）。 */
    @Scheduled(fixedDelayString = "${rag.slo.evaluate-interval-ms:15000}",
            initialDelayString = "${rag.slo.initial-delay-ms:20000}")
    public void evaluate() {
        if (!properties.isEnabled() || !properties.isAlertEnabled()) {
            return;
        }
        try {
            evaluateDimensions();
            evaluateHotkeys();
            evaluatePool();
        } catch (RuntimeException e) {
            log.warn("[slo-alert] 评估异常: {}", e.getMessage());
        }
    }

    private void evaluateDimensions() {
        int minSamples = Math.max(1, properties.getMinSamples());
        for (SloWindowStats.DimStat dim : windowStats.snapshot()) {
            if (!"tenant".equals(dim.dimType()) && !"kb".equals(dim.dimType())) {
                continue;
            }
            SloWindowStats.Stat stat = dim.stat();
            if (stat.samples() < minSamples) {
                continue;
            }
            SloRuleEvaluator.EffectiveRule rule = "tenant".equals(dim.dimType())
                    ? evaluator.resolve(dim.dimId(), null, null, null)
                    : evaluator.resolve(null, dim.dimId(), null, null);
            String dimension = dim.dimType() + "=" + dim.dimId();
            if (stat.p95Ms() > rule.p95Ms()) {
                raise(dim.dimType(), dim.dimId(), RULE_P95, rule.p95Ms(), stat.p95Ms(),
                        "P95 " + Math.round(stat.p95Ms()) + "ms 超过阈值 " + rule.p95Ms()
                                + "ms（样本 " + stat.samples() + "，窗口 " + stat.windowSeconds() + "s）",
                        (int) stat.samples(), stat.windowSeconds(), dimension);
            }
            if (stat.errorRate() > rule.errorRate()) {
                raise(dim.dimType(), dim.dimId(), RULE_ERROR_RATE, rule.errorRate(), stat.errorRate(),
                        "错误率 " + pct(stat.errorRate()) + " 超过阈值 " + pct(rule.errorRate())
                                + "（错误 " + stat.errors() + "/" + stat.samples() + "）",
                        (int) stat.samples(), stat.windowSeconds(), dimension);
            }
            if (stat.slowRatio() > properties.getSlowRatioThreshold()) {
                raise(dim.dimType(), dim.dimId(), RULE_SLOW_RATIO, properties.getSlowRatioThreshold(),
                        stat.slowRatio(),
                        "慢请求占比 " + pct(stat.slowRatio()) + " 超过阈值 "
                                + pct(properties.getSlowRatioThreshold()) + "（阈值口径 "
                                + rule.slowThresholdMs() + "ms）",
                        (int) stat.samples(), stat.windowSeconds(), dimension);
            }
        }
    }

    private void evaluateHotkeys() {
        Map<String, Long> perTenant = new LinkedHashMap<>();
        for (Map<String, Object> hot : hotKeyDetector.hotList(null)) {
            Object tenant = hot.get("tenantId");
            String key = tenant == null ? "tenant-default" : String.valueOf(tenant);
            perTenant.merge(key, 1L, Long::sum);
        }
        long threshold = Math.max(1, properties.getHotkey().getThreshold());
        for (Map.Entry<String, Long> entry : perTenant.entrySet()) {
            if (entry.getValue() >= threshold) {
                raise("tenant", entry.getKey(), RULE_HOTKEY_STORM, threshold, entry.getValue(),
                        "热点 Key 数 " + entry.getValue() + " 达到熔断阈值 " + threshold
                                + "（窗口 " + properties.getHotkey().getWindowSeconds() + "s）",
                        entry.getValue().intValue(), properties.getWindowSeconds(), "tenant=" + entry.getKey());
            }
        }
    }

    private void evaluatePool() {
        Map<String, Object> view = poolManager.view();
        Object normal = view.get("normal");
        if (!(normal instanceof Map<?, ?> pool)) {
            return;
        }
        Object queue = pool.get("queue");
        Object capacity = pool.get("queueCapacity");
        if (!(queue instanceof Number q) || !(capacity instanceof Number c) || c.longValue() <= 0) {
            return;
        }
        double ratio = q.doubleValue() / c.doubleValue();
        if (ratio >= 0.8d) {
            raise("pool", "normal", RULE_POOL_SATURATION, 0.8d, ratio,
                    "正常池排队 " + q.longValue() + "/" + c.longValue() + "（" + pct(ratio) + "）",
                    q.intValue(), properties.getWindowSeconds(), "pool=normal");
        }
    }

    private void raise(String dimType, String dimId, String rule, double threshold, double current,
                       String detailText, int samples, long windowSeconds, String dimension) {
        String key = dimType + "|" + dimId + "|" + rule;
        long now = System.currentTimeMillis();
        Long previous = lastAlertAt.get(key);
        if (previous != null && now - previous < properties.getAlertCooldownSeconds() * 1000L) {
            return;
        }
        AlarmTicketService service = ticketService.getIfAvailable();
        if (service == null) {
            return;
        }
        String traceId = MDC.get("traceId");
        if (traceId == null || traceId.isBlank()) {
            traceId = "slo-" + dimType + "-" + dimId + "-" + now;
        }
        String detail = "[SLO] " + dimension + " " + detailText + "；看板 " + properties.getDashboardUrl();
        RuleFinding finding = new RuleFinding(rule, RootCauseType.UNKNOWN, RuleFinding.GLOBAL_SCOPE,
                null, null, null, threshold, current, detail, List.of(), traceId);
        MetricSnapshot snapshot = new MetricSnapshot();
        snapshot.setKbId(RuleFinding.GLOBAL_SCOPE);
        snapshot.setFrom(LocalDateTime.now().minusSeconds(windowSeconds));
        snapshot.setTo(LocalDateTime.now());
        snapshot.setSampleCount(samples);
        try {
            Map<String, Object> result = service.createOrMerge(finding, snapshot, traceId);
            lastAlertAt.put(key, now);
            log.warn("[slo-alert] 触发 {} {} 当前 {}（阈值 {}）→ 工单 {} {}", rule, dimension, current, threshold,
                    result.get("kind"), result.get("ticketId"));
        } catch (RuntimeException e) {
            log.warn("[slo-alert] 开单失败 {} {}: {}", rule, dimension, e.getMessage());
        }
    }

    private static String pct(double rate) {
        return String.format(java.util.Locale.ROOT, "%.2f%%", rate * 100d);
    }
}
