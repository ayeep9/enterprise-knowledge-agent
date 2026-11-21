package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;

/**
 * ============================================================================
 * P10 桥接层热刷新观测（门禁②：Nacos 改参免重启）
 * ----------------------------------------------------------------------------
 * Nacos 配置变更 → Spring Cloud 发布 EnvironmentChangeEvent →
 *   ConfigurationPropertiesRebinder 重绑 BridgeProperties；
 *   {@code @RefreshScope} 的 Spring AI ChatModel 在下次调用时按新参数重建；
 * 本监听器只做日志留痕，便于在启动/运行日志中直接确认桥接层拿到了新参数。
 * ============================================================================
 */
public class BridgeRefreshListener {

    private static final Logger log = LoggerFactory.getLogger(BridgeRefreshListener.class);

    private final BridgeProperties properties;

    public BridgeRefreshListener(BridgeProperties properties) {
        this.properties = properties;
    }

    @EventListener
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        log.info("[Bridge] 检测到配置变更 keys={} → Spring AI ChatModel 将按新参数重建，桥接层当前生效值：{}",
                event.getKeys(), properties.describe());
    }
}
