package com.rag.gateway.tenant;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * 租户指标（P30，Micrometer）：配额使用率、跨租户拦截、隔离/脱敏开关状态。
 */
@Component
public class TenantMetrics {

    private final MeterRegistry registry;

    private final Map<String, AtomicInteger> quotaGauges = new ConcurrentHashMap<>();

    /**
     * 构造。
     *
     * @param registry Micrometer 注册表
     */
    public TenantMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 更新配额使用量（Gauge，按 tenant_id + quota_type 分桶）。
     *
     * @param tenantId 租户
     * @param quotaType 配额类型
     * @param used 已用量
     */
    public void quotaUsage(String tenantId, String quotaType, double used) {
        String key = tenantId + "|" + quotaType;
        AtomicInteger value = quotaGauges.computeIfAbsent(key, k -> {
            AtomicInteger holder = new AtomicInteger();
            Gauge.builder("rag.tenant.quota.usage", holder, AtomicInteger::doubleValue)
                    .tag("tenant_id", tenantId).tag("quota_type", quotaType).register(registry);
            return holder;
        });
        value.set((int) Math.round(used));
    }

    /**
     * 累计跨租户拦截。
     *
     * @param source 来源租户
     * @param target 目标租户
     */
    public void crossBlocked(String source, String target) {
        Counter.builder("rag.tenant.cross_tenant_block").tag("source", source).tag("target", target)
                .register(registry).increment();
    }

    /**
     * 记录隔离开关（1=开，0=关）。
     *
     * @param tenantId 租户
     * @param enabled 开关
     */
    public void isolationEnabled(String tenantId, boolean enabled) {
        Gauge.builder("rag.tenant.isolation.enabled", () -> enabled ? 1 : 0)
                .tag("tenant_id", tenantId).register(registry);
    }
}