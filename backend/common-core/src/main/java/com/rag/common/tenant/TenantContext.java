package com.rag.common.tenant;

import java.util.function.Supplier;

/**
 * 租户上下文（P30）：请求线程内的 tenantId + 隔离开关 + 脱敏开关。
 *
 * <p>默认租户固定为 {@code tenant-default}，存量数据在 V17 迁移时统一回填到该租户；
 * 未设置上下文（定时任务、启动种子、单元测试）一律按默认租户处理，保证旧链路可用。</p>
 */
public final class TenantContext {

    /** 默认租户（存量数据归属）。 */
    public static final String DEFAULT_TENANT = "tenant-default";

    private static final ThreadLocal<State> HOLDER = new ThreadLocal<>();

    private TenantContext() {
    }

    /** 请求级租户状态。 */
    public record State(String tenantId, boolean enabled, boolean desensitizeEnabled) {
    }

    /**
     * 写入当前请求租户。
     *
     * @param tenantId           租户 ID（空则默认租户）
     * @param enabled            租户隔离是否启用
     * @param desensitizeEnabled 脱敏是否启用
     */
    public static void set(String tenantId, boolean enabled, boolean desensitizeEnabled) {
        String id = (tenantId == null || tenantId.isBlank()) ? DEFAULT_TENANT : tenantId.trim();
        HOLDER.set(new State(id, enabled, desensitizeEnabled));
    }

    /** 兼容旧调用：只设置租户，默认开启隔离与脱敏。 */
    public static void set(String tenantId) {
        set(tenantId, true, true);
    }

    /** 当前租户 ID（永不为 null）。 */
    public static String currentTenant() {
        State s = HOLDER.get();
        return s == null || s.tenantId() == null || s.tenantId().isBlank() ? DEFAULT_TENANT : s.tenantId();
    }

    /** 当前租户 ID（未显式设置时返回 null，供需要区分“未登录”的场景）。 */
    public static String currentTenantOrNull() {
        State s = HOLDER.get();
        return s == null ? null : s.tenantId();
    }

    /** 隔离是否启用（Nacos rag.tenant.enabled 与灰度共同决定）。 */
    public static boolean isEnabled() {
        State s = HOLDER.get();
        return s == null || s.enabled();
    }

    /** 当前租户是否启用脱敏。 */
    public static boolean isDesensitizeEnabled() {
        State s = HOLDER.get();
        return s == null || s.desensitizeEnabled();
    }

    /** 清理（Filter finally 必须调用，避免线程复用串租户）。 */
    public static void clear() {
        HOLDER.remove();
    }

    /** 当前完整状态（可空），供 P31 SLO 线程池跨线程传递并原样恢复。 */
    public static State currentStateOrNull() {
        return HOLDER.get();
    }

    /** 恢复指定状态（null 表示恢复为未设置）。 */
    public static void restore(State previous) {
        if (previous == null) {
            HOLDER.remove();
        } else {
            HOLDER.set(previous);
        }
    }

    /**
     * 以指定租户执行一段逻辑（种子数据/后台任务用），结束后恢复原状态。
     *
     * @param tenantId 租户
     * @param action   逻辑
     * @param <T>      返回类型
     * @return 逻辑返回值
     */
    public static <T> T runAs(String tenantId, Supplier<T> action) {
        State previous = HOLDER.get();
        try {
            set(tenantId, true, true);
            return action.get();
        } finally {
            if (previous == null) {
                HOLDER.remove();
            } else {
                HOLDER.set(previous);
            }
        }
    }
}