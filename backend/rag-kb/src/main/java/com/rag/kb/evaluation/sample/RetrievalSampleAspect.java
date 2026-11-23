package com.rag.kb.evaluation.sample;

import com.rag.kb.retrieval.cache.CacheAccessSignal;
import com.rag.rag.retrieve.HybridChunk;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * 检索采样切面 RetrievalSampleAspect（P23 交付物 1 / 门禁①）
 * ----------------------------------------------------------------------------
 * 切点：HybridRetriever.retrieve(String, Set<Long>)
 * 顺序：ORDER = LOWEST_PRECEDENCE - 10
 *   P22 ExperimentAspect(+10) → **本切面(LOWEST-10)** → P20 RetrievalCacheAspect(LOWEST)
 *   因此在切面内既能读到 ExperimentContext（实验标签），又能读到缓存装饰器
 *   写入的 CacheAccessSignal（命中状态）；缓存命中/旁路同样会被采样。
 *
 * 只做「计时 + 读取信号 + 交给采样器」，无任何阻塞调用；finally 必清 ThreadLocal。
 * ============================================================================
 */
@Slf4j
@Aspect
public class RetrievalSampleAspect implements Ordered {

    private final RetrievalSampleSampler sampler;

    public RetrievalSampleAspect(RetrievalSampleSampler sampler) {
        this.sampler = sampler;
    }

    @Around("execution(* com.rag.rag.retrieve.HybridRetriever.retrieve(..)) && args(query, visibleDocIds)")
    public Object around(ProceedingJoinPoint pjp, String query, Set<Long> visibleDocIds) throws Throwable {
        CacheAccessSignal.clear();
        long started = System.nanoTime();
        Object result;
        try {
            result = pjp.proceed();
        } catch (Throwable t) {
            CacheAccessSignal.clear();
            throw t;
        }
        long millis = (System.nanoTime() - started) / 1_000_000L;
        String cacheStatus = CacheAccessSignal.getAndClear();
        if (cacheStatus == null) {
            cacheStatus = CacheAccessSignal.BYPASS;
        }
        try {
            @SuppressWarnings("unchecked")
            List<HybridChunk> chunks = result instanceof List ? (List<HybridChunk>) result : List.of();
            sampler.maybeSample(query, visibleDocIds, chunks, millis, cacheStatus);
        } catch (Exception e) {
            log.warn("[Evaluation] 采样切面异常（忽略，不影响检索） err={}", e.getMessage());
        }
        return result;
    }

    @Override
    public int getOrder() {
        // 必须比 P20 缓存切面（LOWEST_PRECEDENCE）更外层，否则缓存命中时内层切面根本不执行，
        // 采样只能看到 MISS，报表里的「缓存命中率」恒为 0（门禁②④要求记录 hit/miss）。
        return Ordered.LOWEST_PRECEDENCE - 10;
    }
}
