package com.rag.gateway.obs;

import com.rag.agent.metrics.AgentMetricsService;
import com.rag.agent.metrics.AgentMetricsSettings;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * 双引擎指标告警评估器 AgentMetricsAlertEvaluator（P27 门禁⑥ 告警联动 P25 诊断）
 * ----------------------------------------------------------------------------
 * 数据源：AgentMetricsService 的内存滑动窗口（与 Prometheus 同源同口径，
 *        不反向依赖 Prometheus 查询接口，避免引入额外 HTTP 依赖与抓取延迟）。
 * 判定：每个引擎分别判「错误率 > error-rate-threshold」与「P95 > p95-threshold-ms」，
 *      样本数 < min-samples 时跳过（冷启动抖动不告警）。
 * 落单：复用 P25 AlarmTicketService.createOrMerge —— 天然具备去噪合并、静默期、
 *      最大 OPEN 数上限、审计与推送能力；根因复用 UNKNOWN（硬约束：不新增
 *      RootCauseType 枚举值，P25 的 root-causes 数量与 E2E 断言保持稳定），
 *      规则名以 AGENT_ 前缀区分，工单 view() 会追加 metrics/dashboard 链接。
 * 开关：rag.agent.metrics.alert-enabled=false 时整轮跳过（与采集开关独立）。
 * ============================================================================
 */
@Slf4j
@Component
public class AgentMetricsAlertEvaluator {

    /** 错误率告警规则名（工单 triggerRule，AGENT_ 前缀用于链接补全）。 */
    public static final String RULE_ERROR_RATE = "AGENT_ENGINE_ERROR_RATE";

    /** P95 延迟告警规则名。 */
    public static final String RULE_P95_LATENCY = "AGENT_P95_LATENCY";

    /** 同一引擎同一规则的告警冷却（秒）：冷却期内不重复开单（工单侧还有 dedupe 兜底）。 */
    private final Map<String, Long> lastAlertAt = new ConcurrentHashMap<>();

    private final AgentMetricsService metrics;

    private final AgentMetricsSettings settings;

    private final ObjectProvider<AlarmTicketService> ticketService;

    public AgentMetricsAlertEvaluator(AgentMetricsService metrics, AgentMetricsSettings settings,
                                      ObjectProvider<AlarmTicketService> ticketService) {
        this.metrics = metrics;
        this.settings = settings;
        this.ticketService = ticketService;
    }

    /**
     * 周期评估（Nacos 修改 evaluate-interval-ms 对已启动的调度不生效，需重启；
     * 开关与阈值均实时读取，满足门禁②「热生效」要求）。
     */
    @Scheduled(fixedDelayString = "${rag.agent.metrics.evaluate-interval-ms:30000}",
            initialDelayString = "${rag.agent.metrics.initial-delay-ms:20000}")
    public void evaluate() {
        if (!settings.enabled() || !settings.alertEnabled()) {
            return;
        }
        Map<String, AgentMetricsService.WindowStat> stats;
        try {
            stats = metrics.windowStats();
        } catch (RuntimeException e) {
            log.debug("[AgentMetricsAlert] 窗口统计读取失败: {}", e.getMessage());
            return;
        }
        int minSamples = settings.minSamples();
        for (Map.Entry<String, AgentMetricsService.WindowStat> entry : stats.entrySet()) {
            String engine = entry.getKey();
            AgentMetricsService.WindowStat stat = entry.getValue();
            if (stat.samples() < minSamples) {
                continue;
            }
            if (stat.errorRate() > settings.errorRateThreshold()) {
                raiseCore(engine, RULE_ERROR_RATE, settings.errorRateThreshold(), stat.errorRate(),
                        "错误率 " + pct(stat.errorRate()) + " 超过阈值 "
                                + pct(settings.errorRateThreshold()) + "（失败 " + stat.failures()
                                + "/" + stat.samples() + "，窗口 " + stat.windowSeconds() + "s）",
                        stat.samples(), stat.windowSeconds());
            }
            if (stat.p95Ms() > settings.p95ThresholdMs()) {
                raiseCore(engine, RULE_P95_LATENCY, settings.p95ThresholdMs(), stat.p95Ms(),
                        "P95 " + stat.p95Ms() + "ms 超过阈值 " + settings.p95ThresholdMs()
                                + "ms（平均 " + stat.avgMs() + "ms，样本 " + stat.samples()
                                + "，窗口 " + stat.windowSeconds() + "s）",
                        stat.samples(), stat.windowSeconds());
            }
        }
    }

    /**
     * 外部告警入口（Alertmanager webhook 或手工演练）：按指定引擎与规则直接走开单流程。
     *
     * @param engine  引擎标签（spring-ai-alibaba / self-built；空则 unknown）
     * @param rule    规则名（AGENT_ 前缀）
     * @param current 当前值（错误率为 0~1，延迟为毫秒）
     * @param detail  可读描述
     * @return 开单结果（kind/ticketId）；冷却期内返回 skipped
     */
    public Map<String, Object> ingestAlert(String engine, String rule, double current, String detail) {
        String e = engine == null || engine.isBlank() ? "unknown" : engine;
        String ruleName = rule == null || rule.isBlank() ? RULE_ERROR_RATE : rule;
        return raiseCore(e, ruleName, current, current, detail, Math.max(1, settings.minSamples()),
                settings.windowSeconds());
    }

    /** 判定冷却 → 构造 RuleFinding → 复用 P25 开单。 */
    private Map<String, Object> raiseCore(String engine, String rule, double threshold, double current,
                                          String detailText, int samples, long windowSeconds) {
        String key = engine + "|" + rule;
        long now = System.currentTimeMillis();
        long cooldownMs = settings.alertCooldownSeconds() * 1000L;
        Long previous = lastAlertAt.get(key);
        if (previous != null && now - previous < cooldownMs) {
            log.debug("[AgentMetricsAlert] 冷却期内跳过 {} engine={}", rule, engine);
            return Map.of("kind", "skipped", "reason", "cooldown");
        }
        AlarmTicketService service = ticketService.getIfAvailable();
        if (service == null) {
            log.debug("[AgentMetricsAlert] AlarmTicketService 不可用，跳过 {} engine={}", rule, engine);
            return Map.of("kind", "skipped", "reason", "ticket-service-unavailable");
        }
        String traceId = MDC.get("traceId");
        if (traceId == null || traceId.isBlank()) {
            traceId = "agent-metrics-" + engine + "-" + now;
        }
        String detail = "[双引擎指标] engine=" + engine + " " + detailText
                + "；指标入口 /actuator/prometheus，看板 " + settings.dashboardUrl();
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
            log.warn("[AgentMetricsAlert] 触发 {} engine={} 当前 {}（阈值 {}）→ 工单 {} {}",
                    rule, engine, current, threshold, result.get("kind"), result.get("ticketId"));
            return result;
        } catch (RuntimeException e) {
            // 告警不能影响业务线程与调度线程
            log.warn("[AgentMetricsAlert] 开单失败 {} engine={}: {}", rule, engine, e.getMessage());
            return Map.of("kind", "failed", "reason", String.valueOf(e.getMessage()));
        }
    }

    /** 百分比格式化（保留 2 位小数）。 */
    private static String pct(double rate) {
        return String.format(java.util.Locale.ROOT, "%.2f%%", rate * 100d);
    }
}
