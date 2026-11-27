package com.rag.gateway.slo;

import org.springframework.beans.BeanUtils;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * ============================================================================
 * SLO 配置热刷新 SloConfigRefresher（P31 门禁①②③⑤⑥）
 * ----------------------------------------------------------------------------
 * Nacos 发布 rag.slo.* 后由 EnvironmentChangeEvent 触发：
 *   1) 用 Binder 把最新配置重新绑定到 SloProperties（阈值/开关/池参数立即生效）；
 *   2) 调用 SloThreadPoolManager.refresh() 应用并发度与队列上限；
 *   3) 打印关键配置，便于门禁断言热更新生效（进程 pid 不变）。
 * 说明：@Scheduled 的 interval 属于调度元数据，改配置需重启；阈值与开关实时读取。
 * ============================================================================
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SloConfigRefresher implements ApplicationListener<EnvironmentChangeEvent> {

    private final ConfigurableEnvironment environment;

    private final SloProperties properties;

    private final SloThreadPoolManager poolManager;

    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        boolean sloChanged = event.getKeys().stream().anyMatch(key -> key.startsWith("rag.slo"));
        if (!sloChanged) {
            return;
        }
        // 绑定到全新实例再整体拷贝：Binder 绑定是"合并"语义，直接绑定到单例会保留
        // Nacos 中已删除的租户/空间/模型覆盖项，导致撤回配置后仍命中旧阈值（门禁① 实测缺陷）。
        SloProperties fresh = new SloProperties();
        Binder.get(environment).bind("rag.slo", Bindable.ofInstance(fresh));
        BeanUtils.copyProperties(fresh, properties);
        poolManager.refresh();
        log.info("[slo] 配置热刷新完成 enabled={} alertEnabled={} slowThresholdMs={} slowRatio={} "
                        + "poolEnabled={} normal={} slow={} queue={} hotkey={}/{} bypass={} sample={}/{}",
                properties.isEnabled(), properties.isAlertEnabled(), properties.getSlowThresholdMs(),
                properties.getSlowRatioThreshold(), properties.getPool().isEnabled(),
                properties.getPool().getNormalConcurrency(), properties.getPool().getSlowConcurrency(),
                properties.getPool().getQueueCapacity(), properties.getHotkey().isEnabled(),
                properties.getHotkey().getThreshold(), properties.getHotkey().isBypassEnabled(),
                properties.getSlowSample().isEnabled(), properties.getSlowSample().getThresholdMs());
    }
}