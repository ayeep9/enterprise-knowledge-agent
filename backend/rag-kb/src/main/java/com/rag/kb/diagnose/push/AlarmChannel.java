package com.rag.kb.diagnose.push;

import com.rag.kb.diagnose.config.AlarmPushProperties;
import com.rag.kb.entity.AlarmTicketEntity;

/**
 * ============================================================================
 * 告警推送渠道 SPI AlarmChannel（P25 交付物 4）
 * ----------------------------------------------------------------------------
 * 内置日志渠道与 Webhook 渠道；新增渠道（钉钉/企微/飞书）实现本接口并注册 Bean 即可。
 * 渠道实现不得抛出业务异常打断其它渠道（由 AlarmPushService 统一 try/catch）。
 * ============================================================================
 */
public interface AlarmChannel {

    /** 渠道名。 */
    String name();

    /** 是否启用（读 Nacos 热配置）。 */
    boolean enabled(AlarmPushProperties properties);

    /**
     * 发送。
     *
     * @param ticket     工单
     * @param properties 推送配置
     * @return 渠道回执（用于日志/状态）
     * @throws Exception 发送失败
     */
    String send(AlarmTicketEntity ticket, AlarmPushProperties properties) throws Exception;
}
