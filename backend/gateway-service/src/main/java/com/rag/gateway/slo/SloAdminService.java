package com.rag.gateway.slo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.dto.response.ChatResponse;
import com.rag.common.tenant.SensitiveMasker;
import com.rag.common.tenant.TenantContext;
import com.rag.gateway.chat.ChatService;
import com.rag.common.session.SessionService;
import com.rag.gateway.tenant.TenantAdminService;

import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * SLO 运维服务 SloAdminService（P31 门禁①③⑤，接口 /api/slo/**）
 * ----------------------------------------------------------------------------
 * 职责：
 *   - 大盘总览：按租户/空间聚合窗口 P95/P99/错误率/慢占比 + 慢采样与热点清单；
 *   - 慢查询检索与回放：平台 ADMIN 可按 traceId 回放复现（写 replay_count）；
 *   - 权限：平台超管看全租户，租户管理员仅本租户（复用 P30 TenantAdminService）。
 * 边界：
 *   - 跨租户查询全部用 JdbcTemplate 显式拼 tenant_id 条件，绕过 @TenantId；
 *   - 回放拒绝高危删除类问题（1016），避免复现产生副作用；
 *   - 返回体中的入参统一走 SensitiveMasker（尊重租户脱敏开关）。
 * ============================================================================
 */
@Service
@RequiredArgsConstructor
public class SloAdminService {

    private static final Logger log = LoggerFactory.getLogger(SloAdminService.class);

    /** 高危问题（与 AgentIntentPolicy.HIGH_RISK 同口径）：回放禁止产生删除类副作用。 */
    private static final Pattern HIGH_RISK = Pattern.compile("(删除|删掉|移除)");

    private final SloProperties properties;

    private final SloRuleEvaluator evaluator;

    private final SloWindowStats windowStats;

    private final SloThreadPoolManager poolManager;

    private final HotKeyDetector hotKeyDetector;

    private final SlowQuerySampler sampler;

    private final SloPriorityService priorityService;

    private final TenantAdminService tenantAdminService;

    private final JdbcTemplate jdbcTemplate;

    private final SessionService sessionService;

    private final ChatService chatService;

    /**
     * SLO 大盘总览。
     *
     * @param userId          当前用户
     * @param requestedTenant 指定租户（可空，仅平台超管可跨租户）
     * @return 总览
     */
    public Map<String, Object> overview(String userId, String requestedTenant) {
        String scope = tenantAdminService.resolveAuditScope(userId, requestedTenant);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", properties.isEnabled());
        out.put("windowSeconds", properties.getWindowSeconds());
        out.put("scope", scope == null ? "ALL" : scope);
        out.put("pools", poolManager.view());

        List<Map<String, Object>> dims = new ArrayList<>();
        long totalSamples = 0;
        long totalErrors = 0;
        long totalSlow = 0;
        for (SloWindowStats.DimStat dim : windowStats.snapshot()) {
            if (!"tenant".equals(dim.dimType()) && !"kb".equals(dim.dimType())) {
                continue;
            }
            if (scope != null && "tenant".equals(dim.dimType()) && !scope.equals(dim.dimId())) {
                continue;
            }
            SloWindowStats.Stat stat = dim.stat();
            totalSamples += stat.samples();
            totalErrors += stat.errors();
            totalSlow += Math.round(stat.slowRatio() * stat.samples());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dimType", dim.dimType());
            m.put("dimId", dim.dimId());
            m.put("samples", stat.samples());
            m.put("errors", stat.errors());
            m.put("p95Ms", stat.p95Ms());
            m.put("p99Ms", stat.p99Ms());
            m.put("avgMs", stat.avgMs());
            m.put("errorRate", stat.errorRate());
            m.put("slowRatio", stat.slowRatio());
            SloRuleEvaluator.EffectiveRule rule = "tenant".equals(dim.dimType())
                    ? evaluator.resolve(dim.dimId(), null, null, null)
                    : evaluator.resolve(null, dim.dimId(), null, null);
            m.put("p95TargetMs", rule.p95Ms());
            m.put("errorRateTarget", rule.errorRate());
            m.put("breached", stat.samples() >= properties.getMinSamples()
                    && (stat.p95Ms() > rule.p95Ms() || stat.errorRate() > rule.errorRate()
                    || stat.slowRatio() > properties.getSlowRatioThreshold()));
            dims.add(m);
        }
        out.put("dimensions", dims);
        out.put("samples", totalSamples);
        out.put("errors", totalErrors);
        out.put("slowSamples", totalSlow);
        out.put("slowRatio", totalSamples == 0 ? 0 : (double) totalSlow / totalSamples);

        Map<String, Object> db = slowQueryTotals(scope);
        out.put("slowQuery", db);
        out.put("hotkeys", hotKeyDetector.hotList(scope));
        out.put("sampler", sampler.stats());
        out.put("rules", rules());
        return out;
    }

    /**
     * 慢查询采样检索。
     *
     * @param userId          当前用户
     * @param requestedTenant 指定租户（可空）
     * @param traceId         链路过滤（可空）
     * @param engineMode      引擎过滤（可空）
     * @param limit           条数（1–200）
     * @return {total, items}
     */
    public Map<String, Object> slowQueries(String userId, String requestedTenant, String traceId,
                                           String engineMode, int limit) {
        String scope = tenantAdminService.resolveAuditScope(userId, requestedTenant);
        int size = Math.max(1, Math.min(200, limit));
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (scope != null) {
            where.append(" AND tenant_id = ?");
            args.add(scope);
        }
        if (traceId != null && !traceId.isBlank()) {
            where.append(" AND trace_id = ?");
            args.add(traceId.trim());
        }
        if (engineMode != null && !engineMode.isBlank()) {
            where.append(" AND engine_mode = ?");
            args.add(engineMode.trim());
        }
        Long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rag_slow_query_sample" + where,
                Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, tenant_id, trace_id, user_id, kb_id, engine_mode, model_id, priority, query_text,"
                        + " duration_ms, status_code, error_type, pool, slow_flag, hotkey_flag, replay_count,"
                        + " create_time FROM rag_slow_query_sample" + where
                        + " ORDER BY id DESC LIMIT ?", pageArgs.toArray());
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        rows.forEach(row -> items.add(toView(row)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0 : total);
        out.put("items", items);
        out.put("scope", scope == null ? "ALL" : scope);
        return out;
    }

    /**
     * 按采样 ID 回放（仅平台 ADMIN）。
     *
     * @param userId 当前用户
     * @param id     采样 ID
     * @return 回放结果
     */
    public Map<String, Object> replay(String userId, Long id) {
        priorityService.requirePlatformAdmin(userId);
        Map<String, Object> row = jdbcTemplate.queryForList(
                "SELECT id, tenant_id, trace_id, user_id, kb_id, engine_mode, model_id, query_text"
                        + " FROM rag_slow_query_sample WHERE id = ?", id).stream().findFirst().orElse(null);
        if (row == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "慢查询采样不存在 id=" + id);
        }
        String tenantId = str(row.get("tenant_id"));
        String query = str(row.get("query_text"));
        String sampleUser = str(row.get("user_id"));
        if (query == null || query.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "采样入参为空，无法回放");
        }
        if (HIGH_RISK.matcher(query).find()) {
            throw new BizException(ErrorCode.SLO_REPLAY_BLOCKED, "高危问题禁止回放");
        }
        long start = System.currentTimeMillis();
        Map<String, Object> result = TenantContext.runAs(tenantId == null ? TenantContext.DEFAULT_TENANT : tenantId,
                () -> {
                    String replayUser = sampleUser == null || sampleUser.isBlank() ? userId : sampleUser;
                    Long sessionId = sessionService.createSession(replayUser, "SLO 回放 #" + id).getSessionId();
                    ChatResponse response = chatService.chat(sessionId, query, replayUser);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sampleId", id);
                    m.put("tenantId", TenantContext.currentTenant());
                    m.put("newSessionId", sessionId);
                    m.put("reply", SensitiveMasker.maskIfEnabled(response.getReply()));
                    m.put("traceId", response.getTraceId());
                    m.put("latencyMs", response.getLatencyMs());
                    return m;
                });
        jdbcTemplate.update("UPDATE rag_slow_query_sample SET replay_count = replay_count + 1 WHERE id = ?", id);
        result.put("replayCostMs", System.currentTimeMillis() - start);
        log.info("[slo] 慢查询回放完成 sampleId={} tenant={} newSession={}", id, result.get("tenantId"),
                result.get("newSessionId"));
        return result;
    }

    /** 实时热点清单。 */
    public List<Map<String, Object>> hotkeys(String userId, String requestedTenant) {
        String scope = tenantAdminService.resolveAuditScope(userId, requestedTenant);
        return hotKeyDetector.hotList(scope);
    }

    /** 当前生效阈值（大盘展示）。 */
    public Map<String, Object> rules() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("defaults", properties.getDefaults());
        out.put("tenants", properties.getTenants());
        out.put("kbs", properties.getKbs());
        out.put("engines", properties.getEngines());
        out.put("models", properties.getModels());
        out.put("slowThresholdMs", properties.getSlowThresholdMs());
        out.put("slowRatioThreshold", properties.getSlowRatioThreshold());
        out.put("windowSeconds", properties.getWindowSeconds());
        return out;
    }

    private Map<String, Object> slowQueryTotals(String scope) {
        String suffix = scope == null ? "" : " WHERE tenant_id = ?";
        Object[] args = scope == null ? new Object[0] : new Object[]{scope};
        Map<String, Object> m = new LinkedHashMap<>();
        Number total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rag_slow_query_sample" + suffix,
                Number.class, args);
        Number lastHour = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rag_slow_query_sample"
                + (scope == null ? " WHERE" : suffix + " AND") + " create_time >= DATE_SUB(NOW(), INTERVAL 1 HOUR)",
                Number.class, args);
        Double avg = jdbcTemplate.queryForObject("SELECT AVG(duration_ms) FROM rag_slow_query_sample" + suffix,
                Double.class, args);
        m.put("total", total == null ? 0 : total.longValue());
        m.put("lastHour", lastHour == null ? 0 : lastHour.longValue());
        m.put("avgDurationMs", avg == null ? 0 : Math.round(avg));
        return m;
    }

    /** 采样行 → 接口视图（驼峰字段，入参统一脱敏）。 */
    private Map<String, Object> toView(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("tenantId", row.get("tenant_id"));
        m.put("traceId", row.get("trace_id"));
        m.put("userId", row.get("user_id"));
        m.put("kbId", row.get("kb_id"));
        m.put("engineMode", row.get("engine_mode"));
        m.put("modelId", row.get("model_id"));
        m.put("priority", row.get("priority"));
        Object query = row.get("query_text");
        m.put("queryText", query instanceof String s ? SensitiveMasker.maskIfEnabled(s) : query);
        m.put("durationMs", row.get("duration_ms"));
        m.put("statusCode", row.get("status_code"));
        m.put("errorType", row.get("error_type"));
        m.put("pool", row.get("pool"));
        m.put("slowFlag", row.get("slow_flag"));
        m.put("hotkeyFlag", row.get("hotkey_flag"));
        m.put("replayCount", row.get("replay_count"));
        m.put("createTime", row.get("create_time"));
        return m;
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
