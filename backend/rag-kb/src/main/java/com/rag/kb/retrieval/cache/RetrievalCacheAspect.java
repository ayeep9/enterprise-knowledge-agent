package com.rag.kb.retrieval.cache;

import com.rag.rag.retrieve.HybridChunk;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;

import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * 检索缓存切面 RetrievalCacheAspect（P20）
 * ----------------------------------------------------------------------------
 * 为什么用 AOP 而不是改 RetrievePort / LocalRetrievePort：
 *   1. 硬约束 1 要求「原有检索链路零改动」，P8 HybridRetriever、RRF、重排、
 *      降级熔断全部保持原样，缓存只在调用边界包裹；
 *   2. 装饰器落在 rag-kb，而调用方 RetrievePort 在 agent-service
 *      （agent-service 不依赖 rag-kb），直接实现接口会造成反向依赖；
 *   3. 切面只切 {@code HybridRetriever#retrieve(String, Set)} 这一个方法，
 *      不切私有方法、不切重排器，影响面可用 --debug 一眼确认。
 *
 * 局限（已登记 ADR-13 / 回执偏差）：
 *   - 仅当进程内加载了 rag-kb 时生效（gateway 单进程满足）；
 *   - rag.call-mode=remote 时 rag-service 独立进程不含 rag-kb，该形态暂无缓存，
 *     需要缓存时保持 local 模式或后续把装饰器下沉到 rag-service。
 * ============================================================================
 */
@Slf4j
@Aspect
public class RetrievalCacheAspect implements Ordered {

    private final RetrievalCacheDecorator decorator;

    /**
     * 构造注入（由 RetrievalCacheConfiguration 以 @Bean 装配，避免双代理）。
     *
     * @param decorator 缓存装饰器
     */
    public RetrievalCacheAspect(RetrievalCacheDecorator decorator) {
        this.decorator = decorator;
    }

    /**
     * 包裹 HybridRetriever#retrieve。
     *
     * @param pjp           连接点
     * @param query         用户问题
     * @param visibleDocIds 可见文档集合
     * @return 检索结果
     * @throws Throwable 原检索异常原样抛出（缓存绝不吞错）
     */
    /**
     * 显式声明最内层顺序：P23 采样切面（LOWEST_PRECEDENCE - 10）必须在本切面之外，
     * 才能观测到缓存命中（命中时本切面不会调用被包裹的检索方法）。
     *
     * @return 最低优先级
     */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Around("execution(* com.rag.rag.retrieve.HybridRetriever.retrieve(..)) && args(query, visibleDocIds)")
    public Object around(ProceedingJoinPoint pjp, String query, Set<Long> visibleDocIds) throws Throwable {
        try {
            return decorator.retrieve(query, visibleDocIds, () -> proceed(pjp));
        } catch (LoaderFailure e) {
            throw e.getCause();
        }
    }

    /** 执行真实检索并把受检异常包装为运行时异常（Supplier 限制），由 around 原样还原。 */
    @SuppressWarnings("unchecked")
    private List<HybridChunk> proceed(ProceedingJoinPoint pjp) {
        try {
            Object ret = pjp.proceed();
            return ret == null ? List.of() : (List<HybridChunk>) ret;
        } catch (Throwable t) {
            throw new LoaderFailure(t);
        }
    }

    /**
     * 真实检索异常载体（仅在切面内部使用，最终在 {@link #around} 中还原为原异常）。
     */
    static final class LoaderFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * 包装原始异常。
         *
         * @param cause 原始异常
         */
        LoaderFailure(Throwable cause) {
            super(cause);
        }

        @Override
        public synchronized Throwable getCause() {
            return super.getCause();
        }
    }
}
