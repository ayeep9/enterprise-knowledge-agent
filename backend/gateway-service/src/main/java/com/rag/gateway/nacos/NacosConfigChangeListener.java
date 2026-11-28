package com.rag.gateway.nacos;

import com.alibaba.cloud.nacos.NacosConfigManager;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ============================================================================
 * P30 Nacos 配置变更监听（rag-gateway.yaml）
 * ----------------------------------------------------------------------------
 * 启动就绪后注册监听（不在 Bean 初始化阶段拉远程配置，避免拖慢启动）；
 * 收到变更后与上一份内容做键级 diff，落 nacos_config_audit。
 * 失败只 warn：配置已生效，审计不能反向影响业务。
 * 开关：rag.nacos.audit.enabled=false 时完全不注册。
 * ============================================================================
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NacosConfigChangeListener implements ApplicationListener<ApplicationReadyEvent> {

    private final NacosAuditProperties properties;
    private final NacosConfigAuditService auditService;
    private final ObjectProvider<NacosConfigManager> configManager;

    /** 上一次生效内容（用于 diff 出变更键）。 */
    private final AtomicReference<String> lastContent = new AtomicReference<>();

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!properties.isEnabled()) {
            log.info("[NacosAudit] 审计开关关闭，跳过配置监听");
            return;
        }
        NacosConfigManager manager = configManager.getIfAvailable();
        if (manager == null) {
            log.warn("[NacosAudit] 未装配 NacosConfigManager，跳过配置监听");
            return;
        }
        String dataId = properties.getDataId();
        String group = properties.getGroup();
        try {
            ConfigService configService = manager.getConfigService();
            lastContent.set(configService.getConfig(dataId, group, 3000L));
            configService.addListener(dataId, group, new Listener() {
                @Override
                public void receiveConfigInfo(String configInfo) {
                    onChange(dataId, group, configInfo);
                }

                @Override
                public Executor getExecutor() {
                    return null;
                }
            });
            log.info("[NacosAudit] 已监听配置变更 dataId={} group={}", dataId, group);
        } catch (Exception ex) {
            log.warn("[NacosAudit] 注册配置监听失败 dataId={} err={}", dataId, ex.getMessage());
        }
    }

    private void onChange(String dataId, String group, String newContent) {
        String oldContent = lastContent.getAndSet(newContent);
        if (Objects.equals(oldContent, newContent)) {
            return;
        }
        String changedKeys = ConfigChangeDiffer.changedKeys(oldContent, newContent);
        auditService.record(dataId, group, "nacos-listener", changedKeys, oldContent, newContent);
        log.info("[NacosAudit] 配置变更已记录 dataId={} changedKeys={}", dataId, changedKeys);
    }
}
