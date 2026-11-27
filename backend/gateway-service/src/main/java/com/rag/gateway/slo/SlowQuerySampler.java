package com.rag.gateway.slo;

import java.time.LocalDateTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.rag.common.entity.SlowQuerySampleEntity;
import com.rag.common.repository.SlowQuerySampleRepository;
import com.rag.common.tenant.TenantContext;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * 慢查询采样器 SlowQuerySampler（P31 门禁⑤）
 * ----------------------------------------------------------------------------
 * 职责：
 *   网关层在请求结束时对「耗时 ≥ rag.slo.sample.threshold-ms」的请求异步采样落库，
 *   记录 traceId/入参/租户/空间/引擎/模型/优先级/耗时/状态码/线程栈快照，
 *   供运维按 traceId 回放定位 SLO 问题。
 * 边界：
 *   - 独立单线程有界队列，队列满直接丢弃（绝不反压业务线程）；
 *   - 采样异常只记日志，绝不影响业务响应；
 *   - 落库前恢复租户上下文，保证 @TenantId 写入正确租户；
 *   - 开关 rag.slo.slow-sample.enabled 独立控制，可随时关闭。
 * ============================================================================
 */
@Component
@RequiredArgsConstructor
public class SlowQuerySampler {

    private static final Logger log = LoggerFactory.getLogger(SlowQuerySampler.class);

    private final SloProperties properties;
    private final SlowQuerySampleRepository repository;

    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    private ExecutorService executor;

    @PostConstruct
    public void init() {
        SloProperties.Sample sample = properties.getSlowSample();
        int queue = Math.max(1, sample.getQueueCapacity());
        executor = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), r -> {
                    Thread t = new Thread(r, "slo-slow-sample-1");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 异步采样一次慢请求。
     *
     * @param ctx       请求上下文（可能为 null，降级为无上下文采样）
     * @param query     请求入参
     * @param elapsedMs 总耗时（毫秒）
     * @param status    HTTP 状态码
     * @param errorType 异常类型（可空）
     */
    public void sample(SloRequestContext ctx, String query, long elapsedMs, int status, String errorType) {
        SloProperties.Sample sample = properties.getSlowSample();
        if (!properties.isEnabled() || !sample.isEnabled()) {
            return;
        }
        if (elapsedMs < Math.max(1, sample.getThresholdMs())) {
            return;
        }
        if (executor == null || executor.isShutdown()) {
            dropped.incrementAndGet();
            return;
        }
        String tenantId = ctx == null || ctx.getTenantId() == null || ctx.getTenantId().isBlank()
                ? TenantContext.currentTenant() : ctx.getTenantId();
        SlowQuerySampleEntity entity = new SlowQuerySampleEntity();
        entity.setTenantId(tenantId);
        entity.setTraceId(ctx == null ? TraceIds.current() : ctx.getTraceId());
        entity.setUserId(ctx == null ? null : ctx.getUserId());
        entity.setKbId(ctx == null ? null : ctx.getKbId());
        entity.setEngineMode(ctx == null || ctx.getEngineMode() == null ? "unknown" : ctx.getEngineMode());
        entity.setModelId(ctx == null ? null : ctx.getModelId());
        entity.setPriority(ctx == null ? 2 : ctx.getPriority());
        entity.setQueryText(truncate(query, 4000));
        entity.setDurationMs(elapsedMs);
        entity.setStatusCode(status);
        entity.setErrorType(errorType);
        entity.setPool(ctx == null ? null : ctx.getPool());
        entity.setSlowFlag(Boolean.TRUE);
        entity.setHotkeyFlag(ctx != null && ctx.isHotkey());
        entity.setReplayCount(0);
        entity.setCreateTime(LocalDateTime.now());
        entity.setStackSnapshot(stackSnapshot(sample.getMaxStackChars()));
        try {
            executor.execute(() -> persist(entity, tenantId));
            accepted.incrementAndGet();
        } catch (RejectedExecutionException e) {
            dropped.incrementAndGet();
        }
    }

    private void persist(SlowQuerySampleEntity entity, String tenantId) {
        try {
            TenantContext.State previous = TenantContext.currentStateOrNull();
            try {
                TenantContext.set(tenantId, true, previous != null && previous.desensitizeEnabled());
                repository.save(entity);
            } finally {
                TenantContext.restore(previous);
            }
        } catch (Exception e) {
            failed.incrementAndGet();
            log.warn("[slo] 慢查询采样落库失败 traceId={} err={}", entity.getTraceId(), e.toString());
        }
    }

    /** 采样统计：accepted/dropped/failed。 */
    public java.util.Map<String, Long> stats() {
        return java.util.Map.of("accepted", accepted.get(), "dropped", dropped.get(), "failed", failed.get());
    }

    /** 重置统计（测试用）。 */
    public void resetStats() {
        accepted.set(0);
        dropped.set(0);
        failed.set(0);
    }

    @PreDestroy
    public void shutdown() {
        if (executor != null) {
            executor.shutdown();
            try {
                executor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String stackSnapshot(int maxChars) {
        Throwable t = new Throwable("slow-query-sample");
        String stack = Stream.of(t.getStackTrace())
                .limit(30)
                .map(StackTraceElement::toString)
                .collect(Collectors.joining("\n"));
        return truncate(stack, Math.max(200, maxChars));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 内部小工具：从 MDC 取 traceId，避免采样器依赖具体链路组件。 */
    private static final class TraceIds {
        private TraceIds() {
        }

        static String current() {
            return org.slf4j.MDC.get("traceId");
        }
    }
}