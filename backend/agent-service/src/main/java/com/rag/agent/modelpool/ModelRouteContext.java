package com.rag.agent.modelpool;

/**
 * ============================================================================
 * 路由上下文 ModelRouteContext（P28：用户/会话/空间标签路由入参）
 * ----------------------------------------------------------------------------
 * ThreadLocal 保存当前请求的路由上下文，由 {@link ModelRouteInterceptor} 在
 * AgentFacade / 模型调用入口写入、请求结束清理；模型网关不感知业务入参，
 * 保证 AgentFacade 调用签名零变更（硬约束 1）。
 * ============================================================================
 */
public final class ModelRouteContext {

    /** 当前线程路由上下文。 */
    private static final ThreadLocal<Ctx> HOLDER = new ThreadLocal<>();

    private ModelRouteContext() {
    }

    /**
     * 写入上下文。
     *
     * @param userId    用户 id
     * @param sessionId 会话 id
     * @param spaceId   空间 id
     */
    public static void set(String userId, String sessionId, String spaceId) {
        HOLDER.set(new Ctx(userId, sessionId, spaceId));
    }

    /**
     * 当前上下文。
     *
     * @return 上下文；未设置返回空对象
     */
    public static Ctx current() {
        Ctx c = HOLDER.get();
        return c == null ? new Ctx(null, null, null) : c;
    }

    /** 清理（请求结束必须调用，避免线程池串号）。 */
    public static void clear() {
        HOLDER.remove();
    }

    /**
     * 路由上下文值对象。
     *
     * @param userId    用户 id
     * @param sessionId 会话 id
     * @param spaceId   空间 id
     */
    public record Ctx(String userId, String sessionId, String spaceId) {
    }
}
