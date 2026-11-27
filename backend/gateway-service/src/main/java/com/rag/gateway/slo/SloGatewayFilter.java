package com.rag.gateway.slo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.ApiResponse;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.tenant.TenantContext;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * SLO 网关前置过滤器 SloGatewayFilter（P31 门禁①③④⑤）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1) 请求进入即建立 SLO 上下文：租户/用户/链路/空间/优先级；
 *   2) 租户 QPS 预检，超限直接 429（错误码 1013），不打到业务线程；
 *   3) 放行后统一记账：滑动窗口 P95/P99/错误率、Micrometer 指标、慢查询采样；
 *   4) 根据窗口统计回写 SLO_BREACH 标记与响应头，供大盘/压测断言。
 * 边界：
 *   - 只作用于 /api/**；/api/slo/** 自身不参与统计（避免自证循环）；
 *   - 过滤链异常不吞掉：交给全局异常处理器，finally 仍完成记账；
 *   - rag.slo.enabled=false 时直接放行（零侵入回退）。
 * ============================================================================
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
@RequiredArgsConstructor
public class SloGatewayFilter extends OncePerRequestFilter {

    /** HTTP 429（Servlet API 未提供该常量） */
    private static final int TOO_MANY_REQUESTS = 429;

    private static final Logger log = LoggerFactory.getLogger(SloGatewayFilter.class);

    private static final String KB_HEADER = "X-Kb-Id";

    private final SloProperties properties;

    private final SloRuleEvaluator evaluator;

    private final SloPriorityService priorityService;

    private final SloWindowStats windowStats;

    private final SloMetrics metrics;

    private final SlowQuerySampler sampler;

    private final ObjectMapper objectMapper;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.isEnabled()) {
            return true;
        }
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith("/api/") || uri.startsWith("/api/slo");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        SloRequestContext ctx = new SloRequestContext();
        ctx.setTenantId(TenantContext.currentTenant());
        ctx.setUserId(UserContext.currentUserIdOrNull());
        ctx.setTraceId(MDC.get("traceId"));
        ctx.setKbId(resolveKb(request));
        ctx.setPriority(properties.getPriority().isEnabled() ? priorityService.resolve(ctx.getUserId()) : 2);
        request.setAttribute(SloRequestContext.ATTR, ctx);

        SloRuleEvaluator.EffectiveRule rule = evaluator.resolve(ctx.getTenantId(), ctx.getKbId(), null, null);
        if (!windowStats.allowQps(ctx.getTenantId(), rule.qps())) {
            ctx.addBreach("QPS");
            metrics.breach("tenant", ctx.getTenantId(), "QPS");
            ctx.setStatusCode(TOO_MANY_REQUESTS);
            writeTooMany(response, ctx);
            record(ctx, rule, 0L);
            return;
        }

        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            ctx.setStatusCode(response.getStatus());
            long duration = (System.nanoTime() - start) / 1_000_000L;
            record(ctx, rule, duration);
            if (!response.isCommitted()) {
                if (ctx.getPool() != null) {
                    response.setHeader("X-Slo-Pool", ctx.getPool());
                }
                response.setHeader("X-Slo-Priority", String.valueOf(ctx.getPriority()));
                if (ctx.getBreach() != null && !ctx.getBreach().isBlank()) {
                    response.setHeader("X-Slo-Breach", ctx.getBreach());
                }
                if (ctx.getEngineMode() != null) {
                    response.setHeader("X-Slo-Engine", ctx.getEngineMode());
                }
                if (ctx.getThreadName() != null) {
                    response.setHeader("X-Slo-Thread", ctx.getThreadName());
                }
            }
        }
    }

    private void record(SloRequestContext ctx, SloRuleEvaluator.EffectiveRule rule, long durationMs) {
        boolean ok = ctx.getStatusCode() < 400 && ctx.getErrorType() == null;
        boolean slow = ctx.isSlow() || durationMs >= rule.slowThresholdMs();
        recordDim(ctx, "tenant", ctx.getTenantId(), rule, durationMs, ok, slow);
        if (ctx.getKbId() != null && !ctx.getKbId().isBlank()) {
            recordDim(ctx, "kb", ctx.getKbId(), rule, durationMs, ok, slow);
        }
        metrics.request(ctx.getTenantId(), ctx.getKbId(), ctx.getEngineMode(), ctx.getModelId(),
                ctx.getPriority(), slow, ctx.isHotkey(), ok ? "success" : "error", durationMs);
        if (durationMs >= Math.max(1, properties.getSlowSample().getThresholdMs())) {
            sampler.sample(ctx, ctx.getQuery(), durationMs, ctx.getStatusCode(), ctx.getErrorType());
        }
    }

    private void recordDim(SloRequestContext ctx, String dimType, String dimId, SloRuleEvaluator.EffectiveRule rule,
                           long durationMs, boolean ok, boolean slow) {
        if (dimId == null || dimId.isBlank()) {
            return;
        }
        windowStats.record(dimType, dimId, durationMs, ok, slow);
        SloWindowStats.Stat stat = windowStats.stat(dimType, dimId);
        if (stat.samples() < Math.max(1, properties.getMinSamples())) {
            return;
        }
        if (stat.p95Ms() > rule.p95Ms()) {
            ctx.addBreach("P95");
            metrics.breach(dimType, dimId, "P95");
        }
        if (stat.errorRate() > rule.errorRate()) {
            ctx.addBreach("ERROR_RATE");
            metrics.breach(dimType, dimId, "ERROR_RATE");
        }
        if (stat.slowRatio() > properties.getSlowRatioThreshold()) {
            ctx.addBreach("SLOW_RATIO");
            metrics.breach(dimType, dimId, "SLOW_RATIO");
        }
    }

    private void writeTooMany(HttpServletResponse response, SloRequestContext ctx) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        ApiResponse<Object> api = ApiResponse.fail(ErrorCode.SLO_QPS_EXCEEDED);
        body.put("code", api.getCode());
        body.put("message", api.getMessage());
        body.put("data", null);
        response.setStatus(TOO_MANY_REQUESTS);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("X-Slo-Breach", "QPS");
        response.getWriter().write(objectMapper.writeValueAsString(body));
        log.warn("[slo] 租户 QPS 超限 tenant={} qps={} traceId={}", ctx.getTenantId(), ctx.getPriority(),
                ctx.getTraceId());
    }

    private static String resolveKb(HttpServletRequest request) {
        String header = request.getHeader(KB_HEADER);
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        String param = request.getParameter("kbId");
        return param == null || param.isBlank() ? null : param.trim();
    }
}