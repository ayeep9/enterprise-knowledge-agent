package com.rag.kb.diagnose;

import com.rag.agent.toolkit.audit.ToolAuditEntity;
import com.rag.agent.toolkit.audit.ToolAuditRepository;
import com.rag.common.lock.LockService;
import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.audit.AlarmAuditPublisher;
import com.rag.kb.diagnose.metric.DiagnoseMetrics;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.DiagnosisRule;
import com.rag.kb.diagnose.rule.MetricAggregator;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RuleFinding;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.jpa.domain.Specification;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ============================================================================
 * 诊断引擎 DiagnosisEngine（P25 交付物 1/2）
 * ----------------------------------------------------------------------------
 * 异步旁路：定时调度（或平台管理员手动触发）→ 聚合时间窗指标 → 逐规则评估 →
 * 开单/合并/静默/上限丢弃。全程不触碰检索、缓存、反馈主链路；单规则异常只跳过该规则。
 * 多实例互斥：Redis 分布式锁 rag:lock:diagnose:run（拿不到锁本轮跳过）。
 * ============================================================================
 */
@Slf4j
public class DiagnosisEngine {

    /** 分布式锁键。 */
    public static final String LOCK_KEY = "rag:lock:diagnose:run";

    private final MetricAggregator aggregator;

    private final List<DiagnosisRule> rules;

    private final AlarmTicketService ticketService;

    private final AlarmAuditPublisher audit;

    private final DiagnoseMetrics metrics;

    private final DiagnoseProperties properties;

    private final LockService lockService;

    private final ToolAuditRepository toolAuditRepository;

    private final AtomicBoolean running = new AtomicBoolean(false);

    public DiagnosisEngine(MetricAggregator aggregator, List<DiagnosisRule> rules,
                           AlarmTicketService ticketService, AlarmAuditPublisher audit,
                           DiagnoseMetrics metrics, DiagnoseProperties properties,
                           LockService lockService, ToolAuditRepository toolAuditRepository) {
        this.aggregator = aggregator;
        this.rules = rules;
        this.ticketService = ticketService;
        this.audit = audit;
        this.metrics = metrics;
        this.properties = properties;
        this.lockService = lockService;
        this.toolAuditRepository = toolAuditRepository;
    }

    /**
     * 执行一轮诊断（加分布式锁）。
     *
     * @param onlyKb 只诊断指定空间（null=全部）
     * @return 本轮统计
     */
    public Map<String, Object> runOnce(String onlyKb) {
        if (!properties.isEnabled()) {
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("enabled", false);
            skipped.put("skipped", true);
            skipped.put("reason", "disabled");
            return skipped;
        }
        if (!running.compareAndSet(false, true)) {
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("enabled", true);
            skipped.put("skipped", true);
            skipped.put("reason", "running");
            return skipped;
        }
        long start = System.currentTimeMillis();
        String traceId = "diagnose-" + start;
        try {
            return lockService.callWithLock(LOCK_KEY,
                    Duration.ofSeconds(properties.effectiveLockTtlSeconds()),
                    () -> doRun(onlyKb, traceId, start),
                    () -> {
                        Map<String, Object> skipped = new LinkedHashMap<>();
                        skipped.put("enabled", true);
                        skipped.put("skipped", true);
                        skipped.put("reason", "lock");
                        return skipped;
                    });
        } catch (Exception e) {
            log.warn("[Diagnose] 本轮诊断异常（不影响下轮） err={}", e.toString());
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("enabled", true);
            failed.put("skipped", true);
            failed.put("reason", "error");
            failed.put("error", e.getMessage());
            return failed;
        } finally {
            running.set(false);
        }
    }

    private Map<String, Object> doRun(String onlyKb, String traceId, long start) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime from = properties.windowStart(now);
        long toolFailures = countToolFailures(from);
        List<MetricSnapshot> snapshots = aggregator.aggregate(from, now, onlyKb);

        int findings = 0;
        int created = 0;
        int merged = 0;
        int suppressed = 0;
        int dropped = 0;
        int ruleErrors = 0;
        for (MetricSnapshot snapshot : snapshots) {
            DiagnosisContext ctx = new DiagnosisContext(properties, snapshot, toolFailures, traceId);
            for (DiagnosisRule rule : rules) {
                List<RuleFinding> hits;
                try {
                    hits = rule.evaluate(ctx);
                } catch (Throwable e) {
                    ruleErrors++;
                    log.warn("[Diagnose] 规则 {} 执行失败（跳过） kb={} err={}",
                            rule.name(), snapshot.getKbId(), e.toString());
                    continue;
                }
                if (hits == null || hits.isEmpty()) {
                    continue;
                }
                for (RuleFinding finding : hits) {
                    if (!properties.isRuleEnabled(finding.ruleName())) {
                        continue;
                    }
                    findings++;
                    if (metrics != null) {
                        metrics.onTrigger(finding.rootCause().name());
                    }
                    try {
                        Map<String, Object> r = ticketService.createOrMerge(finding, snapshot, traceId);
                        Object kind = r.get("kind");
                        if ("created".equals(kind)) {
                            created++;
                        } else if ("merged".equals(kind)) {
                            merged++;
                        } else if ("suppressed".equals(kind)) {
                            suppressed++;
                        } else if ("dropped".equals(kind)) {
                            dropped++;
                        }
                    } catch (Throwable e) {
                        ruleErrors++;
                        log.warn("[Diagnose] 开单失败（跳过） rule={} kb={} err={}",
                                finding.ruleName(), finding.kbId(), e.toString());
                    }
                }
            }
        }
        long duration = System.currentTimeMillis() - start;
        if (metrics != null) {
            metrics.recordRun(duration);
        }
        String summary = "spaces=" + snapshots.size() + ",findings=" + findings + ",created=" + created
                + ",merged=" + merged + ",suppressed=" + suppressed + ",dropped=" + dropped
                + ",ruleErrors=" + ruleErrors + ",durationMs=" + duration;
        audit.onEvent(AlarmAuditPublisher.DIAGNOSE_RUN, "system", null,
                onlyKb == null ? "ALL" : onlyKb, traceId, true, summary);
        log.info("[Diagnose] 本轮完成 {} window={}~{}", summary, from, now);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", true);
        data.put("skipped", false);
        data.put("traceId", traceId);
        data.put("windowMinutes", properties.effectiveWindowMinutes());
        data.put("from", from.toString());
        data.put("to", now.toString());
        data.put("spaces", snapshots.size());
        data.put("toolFailures", toolFailures);
        data.put("findings", findings);
        data.put("created", created);
        data.put("merged", merged);
        data.put("suppressed", suppressed);
        data.put("dropped", dropped);
        data.put("ruleErrors", ruleErrors);
        data.put("durationMs", duration);
        return data;
    }

    private long countToolFailures(LocalDateTime from) {
        try {
            Specification<ToolAuditEntity> spec = (root, query, cb) -> cb.and(
                    cb.equal(root.get("success"), false),
                    cb.greaterThanOrEqualTo(root.get("createTime"), from));
            return toolAuditRepository.count(spec);
        } catch (Exception e) {
            log.warn("[Diagnose] 工具失败计数失败（按 0 处理） err={}", e.getMessage());
            return 0L;
        }
    }
}
