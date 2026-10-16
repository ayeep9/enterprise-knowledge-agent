package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 回收站参数 RecycleProperties（rag.recycle.*，P3 项9 新增）
 * ----------------------------------------------------------------------------
 * 控制高危删除改软删后的保留策略与自动清理开关。
 */
@Data
@ConfigurationProperties(prefix = "rag.recycle")
public class RecycleProperties {

    /**
     * 回收站保留期（天）：软删除超过该天数的文档由定时任务自动 purge（彻底删除）。
     * 默认 7 天。
     */
    private int retentionDays = 7;

    /**
     * 过期自动清理开关。
     * 演示代码（Demo）：默认开启，每天凌晨 3 点扫描并 purge 过期文档；
     * 生产推荐写法（Prod）：清理动作改事件驱动（删除 N 天后发延迟消息）或交给独立
     * 调度平台（XXL-Job），多实例下用分布式锁避免重复 purge 同一文档。
     */
    private boolean autoPurgeEnabled = true;
}
