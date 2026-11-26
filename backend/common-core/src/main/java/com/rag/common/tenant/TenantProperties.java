package com.rag.common.tenant;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * 租户配置（P30，Nacos dataId rag-gateway.yaml 下 rag.tenant.*，支持热刷新）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.tenant")
public class TenantProperties {

    /** 全局租户隔离开关；关闭后回退原有空间维度权限。 */
    private boolean enabled = true;

    /** 默认租户（存量数据归属）。 */
    private String defaultTenant = TenantContext.DEFAULT_TENANT;

    /** 灰度租户列表；非空时仅这些租户启用 P30 隔离/配额管控，其余租户保持原有空间权限行为。 */
    private List<String> grayscaleTenants = new ArrayList<>();

    /** 脱敏配置。 */
    private Desensitize desensitize = new Desensitize();

    /** 配额默认值（租户表可覆盖）。 */
    private Quota quota = new Quota();

    /** 脱敏开关与规则。 */
    @Data
    public static class Desensitize {
        /** 全局脱敏开关。 */
        private boolean enabled = true;
        /** 关闭脱敏的租户（按租户单独关闭）。 */
        private List<String> disabledTenants = new ArrayList<>();
        /** 自定义脱敏正则（命中整体替换为 ***）。 */
        private List<String> customPatterns = new ArrayList<>();
    }

    /** 配额阈值。 */
    @Data
    public static class Quota {
        /** 文档总量上限。 */
        private long docLimit = 1000;
        /** 分片总量上限。 */
        private long chunkLimit = 100000;
        /** 会话总量上限。 */
        private long sessionLimit = 10000;
        /** 每日导出次数上限。 */
        private long exportDailyLimit = 200;
        /** 每日模型调用次数上限。 */
        private long modelDailyLimit = 100000;
        /** 配额告警比例（0.8 表示 80% 触发工单）。 */
        private double alertRatio = 0.8;
    }

    /**
     * 租户是否启用 P30 新增管控（灰度）。
     *
     * @param tenantId 租户
     * @return true=启用
     */
    public boolean isGrayscale(String tenantId) {
        return grayscaleTenants == null || grayscaleTenants.isEmpty() || grayscaleTenants.contains(tenantId);
    }

    /**
     * 租户是否开启脱敏。
     *
     * @param tenantId 租户
     * @return true=开启
     */
    public boolean isDesensitizeEnabled(String tenantId) {
        return desensitize != null && desensitize.isEnabled()
                && (desensitize.getDisabledTenants() == null || !desensitize.getDisabledTenants().contains(tenantId));
    }
}