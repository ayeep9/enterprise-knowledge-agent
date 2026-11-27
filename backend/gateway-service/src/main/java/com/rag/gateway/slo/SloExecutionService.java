package com.rag.gateway.slo;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.dto.request.ChatRequest;
import com.rag.common.dto.response.ChatResponse;
import com.rag.common.tenant.TenantContext;
import com.rag.gateway.chat.ChatService;

import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * SLO 请求执行器 SloExecutionService（P31 门禁②③④⑤）
 * ----------------------------------------------------------------------------
 * 职责：
 *   把同步问答请求放进「正常池 / 慢池」执行，按优先级排队；
 *   执行前做热点判定（缓存旁路 / 限流拒绝），执行后回填引擎/模型并登记慢问题；
 *   超时、池饱和、热点拒绝均以业务错误码返回，不破坏正常问答结果。
 * 边界：
 *   - 开关 rag.slo.enabled=false 时完全直连 ChatService（回到 P30 基线行为）；
 *   - 池线程必须恢复租户/用户/MDC 上下文，结束即清理，避免线程复用串租户；
 *   - 本类只服务 POST /api/chat 同步链路，SSE 链路不改。
 * ============================================================================
 */
@Service
@RequiredArgsConstructor
public class SloExecutionService {

    private static final Logger log = LoggerFactory.getLogger(SloExecutionService.class);

    private static final String MDC_TRACE_ID = "traceId";

    private static final String MDC_TENANT_ID = "tenant_id";

    private final SloProperties properties;

    private final SloRuleEvaluator evaluator;

    private final SloPriorityService priorityService;

    private final SloThreadPoolManager poolManager;

    private final SloWindowStats windowStats;

    private final HotKeyDetector hotKeyDetector;

    private final SloHotkeyBypassCache bypassCache;

    private final SlowQueryRegistry slowQueryRegistry;

    private final SloMetrics metrics;

    private final ChatService chatService;

    /**
     * 执行一次 SLO 管控的问答。
     *
     * @param req 问答请求
     * @param ctx 请求上下文（Filter 创建，可空）
     * @return 问答响应
     */
    public ChatResponse chat(ChatRequest req, SloRequestContext ctx) {
        if (!properties.isEnabled() || ctx == null) {
            return chatService.chat(req.getSessionId(), req.getMessage(), UserContext.currentUserId());
        }
        String tenantId = ctx.getTenantId();
        String query = req.getMessage();
        ctx.setQuery(query);
        SloRuleEvaluator.EffectiveRule rule = evaluator.resolve(tenantId, ctx.getKbId(), ctx.getEngineMode(),
                ctx.getModelId());

        // ---------- 热点检测：缓存旁路优先，其次限流拒绝 ----------
        if (properties.getHotkey().isEnabled() && query != null && !query.isBlank()) {
            HotKeyDetector.Hit hit = hotKeyDetector.hit("query", query, tenantId);
            if (hit.hot()) {
                ctx.setHotkey(true);
                metrics.hotkey("query", tenantId);
                String cacheKey = cacheKey(tenantId, ctx.getUserId(), query);
                String cached = bypassCache.get(cacheKey);
                if (cached != null && !cached.isBlank()) {
                    ctx.setBypass(true);
                    ctx.setPool("bypass");
                    ctx.addBreach("HOTKEY_BYPASS");
                    metrics.breach("tenant", tenantId, "HOTKEY_BYPASS");
                    return bypassResponse(req, ctx, cached);
                }
                if (properties.getHotkey().isBypassEnabled()) {
                    ctx.addBreach("HOTKEY_REJECT");
                    metrics.breach("tenant", tenantId, "HOTKEY");
                    throw new BizException(ErrorCode.SLO_HOTKEY_REJECTED);
                }
            }
        }

        boolean slow = slowQueryRegistry.isSlow(tenantId, query);
        ctx.setSlow(slow);
        int priority = properties.getPriority().isEnabled() ? ctx.getPriority() : 2;
        // 请求线程上的租户状态（含 P30 开关/脱敏开关）需带到池线程，不能只带 tenantId
        TenantContext.State tenantState = TenantContext.currentStateOrNull();

        ChatResponse response = execute(req, ctx, slow, priority, rule, tenantState);

        // ---------- 执行后：登记慢问题 + 热点结果缓存 ----------
        long cost = response.getLatencyMs() > 0 ? response.getLatencyMs() : ctx.elapsedMs();
        if (cost >= rule.slowThresholdMs()) {
            slowQueryRegistry.markSlow(tenantId, query);
            metrics.slowQuery(tenantId, ctx.getKbId(), ctx.getEngineMode());
        }
        if (properties.getHotkey().isEnabled() && query != null && !query.isBlank()) {
            bypassCache.put(cacheKey(tenantId, ctx.getUserId(), query), response.getReply());
        }
        fillEngineModel(ctx, response);
        return response;
    }

    private ChatResponse execute(ChatRequest req, SloRequestContext ctx, boolean slow, int priority,
                                 SloRuleEvaluator.EffectiveRule rule, TenantContext.State tenantState) {
        PriorityThreadPoolExecutor pool = poolManager.pick(slow);
        ctx.setPool(pool == null ? "direct" : (slow ? "slow" : "normal"));
        ctx.setPriority(priority);
        Callable<ChatResponse> task = () -> invokeChat(req, ctx, tenantState);
        if (pool == null) {
            return callDirect(task, ctx);
        }
        int timeoutMs = Math.max(1000, properties.getPool().getTimeoutMs());
        Future<ChatResponse> future;
        try {
            future = poolManager.submit(pool, priority, task);
        } catch (RejectedExecutionException e) {
            // 高优先级在饱和时直通执行（保运维/管理员），普通用户直接拒绝并给出指定 code
            if (priority <= 1) {
                ctx.setPool("direct");
                log.warn("[slo] 线程池饱和，高优先级请求直通执行 tenant={} priority={}", ctx.getTenantId(), priority);
                return callDirect(task, ctx);
            }
            ctx.addBreach("PRIORITY_REJECTED");
            metrics.breach("tenant", ctx.getTenantId(), "PRIORITY");
            throw new BizException(ErrorCode.SLO_PRIORITY_REJECTED);
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            ctx.addBreach("TIMEOUT");
            metrics.breach("tenant", ctx.getTenantId(), "TIMEOUT");
            throw new BizException(ErrorCode.SLO_TIMEOUT, "pool=" + ctx.getPool() + " timeoutMs=" + timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new BizException(ErrorCode.SLO_TIMEOUT, "执行被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof BizException biz) {
                throw biz;
            }
            ctx.addBreach("ERROR");
            ctx.setErrorType(cause == null ? e.getClass().getSimpleName() : cause.getClass().getName());
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("SLO 执行失败: " + e.getMessage(), cause);
        }
    }

    private ChatResponse callDirect(Callable<ChatResponse> task, SloRequestContext ctx) {
        try {
            return task.call();
        } catch (RuntimeException e) {
            ctx.setErrorType(e.getClass().getSimpleName());
            throw e;
        } catch (Exception e) {
            ctx.setErrorType(e.getClass().getSimpleName());
            throw new IllegalStateException("SLO 直通执行失败: " + e.getMessage(), e);
        }
    }

    private ChatResponse invokeChat(ChatRequest req, SloRequestContext ctx, TenantContext.State requestTenantState) {
        TenantContext.State tenantState = requestTenantState != null ? requestTenantState : TenantContext.currentStateOrNull();
        String traceId = MDC.get(MDC_TRACE_ID);
        String mdcTenant = MDC.get(MDC_TENANT_ID);
        try {
            if (tenantState != null) {
                TenantContext.restore(tenantState);
            } else {
                TenantContext.set(ctx.getTenantId(), true, true);
            }
            if (ctx.getUserId() != null) {
                UserContext.set(ctx.getUserId());
            }
            if (ctx.getTraceId() != null) {
                MDC.put(MDC_TRACE_ID, ctx.getTraceId());
            }
            MDC.put(MDC_TENANT_ID, ctx.getTenantId());
            ctx.setThreadName(Thread.currentThread().getName());
            ChatResponse response = chatService.chat(req.getSessionId(), req.getMessage(), ctx.getUserId());
            if (response.getLatencyMs() <= 0) {
                response.setLatencyMs(ctx.elapsedMs());
            }
            return response;
        } finally {
            TenantContext.clear();
            UserContext.clear();
            if (traceId == null) {
                MDC.remove(MDC_TRACE_ID);
            } else {
                MDC.put(MDC_TRACE_ID, traceId);
            }
            if (mdcTenant == null) {
                MDC.remove(MDC_TENANT_ID);
            } else {
                MDC.put(MDC_TENANT_ID, mdcTenant);
            }
        }
    }

    private void fillEngineModel(SloRequestContext ctx, ChatResponse response) {
        if (response == null || response.getAgentSteps() == null) {
            return;
        }
        for (ChatResponse.AgentStep step : response.getAgentSteps()) {
            if (step == null || !"ENGINE".equals(step.type()) || !(step.detail() instanceof Map<?, ?> detail)) {
                continue;
            }
            Object engine = detail.get("engine");
            Object model = detail.get("model");
            if (engine != null) {
                ctx.setEngineMode(String.valueOf(engine));
            }
            if (model != null) {
                ctx.setModelId(String.valueOf(model));
            }
            return;
        }
    }

    private ChatResponse bypassResponse(ChatRequest req, SloRequestContext ctx, String cached) {
        ChatResponse response = new ChatResponse();
        response.setReply(cached);
        response.setTraceId(ctx.getTraceId());
        response.setLatencyMs(ctx.elapsedMs());
        response.setSessionId(req.getSessionId());
        response.setAgentSteps(List.of(new ChatResponse.AgentStep("BYPASS",
                Map.of("reason", "HOTKEY_CACHE", "tenant", ctx.getTenantId(), "hotkey", true))));
        ctx.setEngineMode("cache");
        ctx.setModelId("none");
        return response;
    }

    private static String cacheKey(String tenantId, String userId, String query) {
        return (tenantId == null ? TenantContext.DEFAULT_TENANT : tenantId)
                + "|" + (userId == null ? UserContext.DEFAULT_USER : userId)
                + "|" + HotKeyDetector.normalize(query);
    }

    /** 大盘使用的窗口快照。 */
    public List<SloWindowStats.DimStat> windowSnapshot() {
        return windowStats.snapshot();
    }

    /** 当前用户优先级（测试/门禁可直接查询）。 */
    public int priorityOf(String userId) {
        return priorityService.resolve(userId);
    }
}
