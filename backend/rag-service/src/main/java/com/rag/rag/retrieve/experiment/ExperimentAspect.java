package com.rag.rag.retrieve.experiment;

import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;

import java.util.Set;

/**
 * ============================================================================
 * 实验染色切面 ExperimentAspect（P22 交付物 1 的织入点，门禁①③⑤）
 * ----------------------------------------------------------------------------
 * 织入 `HybridRetriever.retrieve(String, Set<Long>)`，顺序 `HIGHEST_PRECEDENCE + 10`：
 * 比 P20 缓存切面（默认 LOWEST_PRECEDENCE）更**外层**，因此缓存 key 生成时
 * ThreadLocal 里已有实验路由 → experimentSig 能进 key（门禁③）。
 *
 * 线程内生命周期严格 try/finally：
 *   resolve → ExperimentContext.set → proceed → finally(onCost + clear)
 * 任何异常都向上抛（绝不吞掉检索异常），clear 保证线程池复用时不串组。
 * 路由本身不抛异常（内部兜底基线），所以这里不需要额外降级分支。
 * ============================================================================
 */
@Slf4j
@Aspect
public class ExperimentAspect implements Ordered {

    private final RetrievalExperimentRouter router;

    /**
     * 构造注入。
     *
     * @param router 实验路由器
     */
    public ExperimentAspect(RetrievalExperimentRouter router) {
        this.router = router;
    }

    /** 比缓存切面更外层。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    /**
     * 检索入口环绕：先染色，再进入原有检索/缓存链路。
     *
     * @param pjp           原方法
     * @param query         问句
     * @param visibleDocIds 可见文档集
     * @return 原方法返回值
     * @throws Throwable 原方法异常原样抛出
     */
    @Around("execution(* com.rag.rag.retrieve.HybridRetriever.retrieve(..)) && args(query, visibleDocIds)")
    public Object around(ProceedingJoinPoint pjp, String query, Set<Long> visibleDocIds) throws Throwable {
        long start = System.currentTimeMillis();
        ExperimentRoute route = router.resolve(query, visibleDocIds);
        ExperimentContext.set(route);
        ExperimentMetrics metrics = router.metricsOrNull();
        try {
            if (metrics != null) {
                metrics.onGroup(route);
            }
            return pjp.proceed();
        } finally {
            long cost = System.currentTimeMillis() - start;
            try {
                if (metrics != null) {
                    metrics.onCost(route, cost);
                }
            } catch (Exception e) {
                log.warn("[Experiment] 耗时指标记录失败：{}", e.getMessage());
            }
            ExperimentContext.clear();
        }
    }
}
