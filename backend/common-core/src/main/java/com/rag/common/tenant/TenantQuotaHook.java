package com.rag.common.tenant;

/**
 * 分片配额钩子（P30）：rag-kb 的导入流水线位于网关下游，无法直接依赖网关的
 * TenantQuotaService，因此在此定义最小钩子，由网关启动时注册实现；
 * 未注册（如独立 rag 进程）时静默跳过，不影响既有导入链路。
 */
public interface TenantQuotaHook {

    /**
     * 写入分片前校验租户分片额度。
     *
     * @param tenantId 租户
     * @param delta    本次将写入的分片数
     */
    void checkChunk(String tenantId, long delta);

    /**
     * 注册全局实现。
     *
     * @param hook 实现
     */
    static void register(TenantQuotaHook hook) {
        Holder.INSTANCE = hook;
    }

    /**
     * 当前实现（可能为 null）。
     *
     * @return 实现
     */
    static TenantQuotaHook get() {
        return Holder.INSTANCE;
    }

    /** 静态持有者（接口字段不可变，另用内部类保存）。 */
    final class Holder {
        private static volatile TenantQuotaHook INSTANCE;

        private Holder() {
        }
    }
}
