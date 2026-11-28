package com.rag.gateway.nacos;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * P30 Nacos 配置变更审计配置（rag.nacos.audit.*）
 * ----------------------------------------------------------------------------
 * enabled   总开关，关闭后不注册监听、不落审计（可 Nacos 一键回退）
 * data-id   监听的配置（默认 rag-gateway.yaml，网关自身的配置集）
 * group     配置分组（默认 DEFAULT_GROUP）
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.nacos.audit")
public class NacosAuditProperties {

    /** 是否启用配置变更审计。 */
    private boolean enabled = true;

    /** 监听的 dataId。 */
    private String dataId = "rag-gateway.yaml";

    /** 配置分组。 */
    private String group = "DEFAULT_GROUP";
}
