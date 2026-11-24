package com.rag.kb.diagnose.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 告警推送配置 AlarmPushProperties（P25，前缀 rag.alarm.push）
 * ----------------------------------------------------------------------------
 * 推送是旁路：enabled=false 只入库不外发；webhook 失败只记审计与指标，绝不回抛。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.alarm.push")
public class AlarmPushProperties {

    /** 推送总开关（false=只生成工单，不向任何渠道推送）。 */
    private boolean enabled = false;

    /** 日志渠道开关（内置，写入 WARN 日志 + 审计）。 */
    private boolean logEnabled = true;

    /** Webhook 渠道开关（对接 IM 等外部系统）。 */
    private boolean webhookEnabled = false;

    /** Webhook 地址。 */
    private String webhookUrl = "";

    /** Webhook 超时（毫秒）。 */
    private long timeoutMs = 3000L;

    /** 生效超时（500~30000 毫秒）。 */
    public long effectiveTimeoutMs() {
        return Math.max(500L, Math.min(30_000L, timeoutMs));
    }
}
