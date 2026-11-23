package com.rag.kb.retrieval.cache;

/**
 * ============================================================================
 * 缓存访问信号 CacheAccessSignal（P23）
 * ----------------------------------------------------------------------------
 * RetrievalCacheDecorator 在每条分支上标记本次检索的缓存结论
 * （HIT_L1 / HIT_L2 / MISS / BYPASS），P23 采样切面在调用链外层读取并随样本落库。
 *
 * 为什么用 ThreadLocal：缓存装饰器与采样切面之间隔着 HybridRetriever，若改
 * retrieve 方法签名会侵入 P8/P9 主链路（违反 P23 硬约束 1）；ThreadLocal 只
 * 增加「写一个枚举、读一次」的开销，且切面 finally 必清，不会污染线程池复用。
 * ============================================================================
 */
public final class CacheAccessSignal {

    /** L1 命中。 */
    public static final String HIT_L1 = "HIT_L1";

    /** L2 命中。 */
    public static final String HIT_L2 = "HIT_L2";

    /** 未命中（回源）。 */
    public static final String MISS = "MISS";

    /** 缓存旁路（开关关闭/跳过/无可见集）。 */
    public static final String BYPASS = "BYPASS";

    private static final ThreadLocal<String> HOLDER = new ThreadLocal<>();

    private CacheAccessSignal() {
    }

    /** 标记本次检索的缓存结论。 */
    public static void mark(String status) {
        if (status == null) {
            HOLDER.remove();
        } else {
            HOLDER.set(status);
        }
    }

    /** 读取当前标记（可为 null）。 */
    public static String peek() {
        return HOLDER.get();
    }

    /** 读取并清除（采样切面使用）。 */
    public static String getAndClear() {
        String value = HOLDER.get();
        HOLDER.remove();
        return value;
    }

    /** 清理（切面 finally 必须调用）。 */
    public static void clear() {
        HOLDER.remove();
    }
}
