package com.rag.common.context;

/**
 * ============================================================================
 * 用户上下文 UserContext（线程级当前登录用户）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：
 *   - 由 UserContextFilter 写入 ThreadLocal，解析优先级：X-Auth-Token（Redis）>
 *     @Deprecated X-User-Id 兼容头；DEFAULT_USER=alice 仅为兜底（白名单路径不写上下文）；
 * 生产推荐写法（Prod）：
 *   - 替换为 JWT/Session 解析出的真实用户，ThreadLocal 务必在 finally 中清理，
 *     异步线程池场景需改用 TransmittableThreadLocal 传递。
 */
public final class UserContext {

    /** 线程本地用户 ID 存储 */
    private static final ThreadLocal<String> CURRENT_USER = new ThreadLocal<>();

    /** 缺省用户（契约：未携带 X-User-Id 视为 alice） */
    public static final String DEFAULT_USER = "alice";

    /** 工具类禁止实例化 */
    private UserContext() {
    }

    /**
     * 写入当前请求用户 ID。
     *
     * @param userId 用户 ID（alice/bob）
     */
    public static void set(String userId) {
        CURRENT_USER.set(userId);
    }

    /**
     * 读取当前用户 ID；缺失时回退缺省用户 alice。
     *
     * @return 当前用户 ID，永不返回 null
     */
    public static String currentUserId() {
        String uid = CURRENT_USER.get();
        return (uid == null || uid.isBlank()) ? DEFAULT_USER : uid;
    }

    /** 清理 ThreadLocal，防止线程复用串号。 */
    public static void clear() {
        CURRENT_USER.remove();
    }

    /** 当前用户（未设置返回 null），供 P31 SLO 线程池跨线程传递。 */
    public static String currentUserIdOrNull() {
        return CURRENT_USER.get();
    }

    /** 恢复指定用户（null 表示清除）。 */
    public static void restore(String userId) {
        if (userId == null) {
            CURRENT_USER.remove();
        } else {
            CURRENT_USER.set(userId);
        }
    }
}
