package com.rag.kb.diagnose.push;

import com.rag.kb.diagnose.config.AlarmPushProperties;
import com.rag.kb.entity.AlarmTicketEntity;
import lombok.extern.slf4j.Slf4j;

/**
 * 日志告警渠道（内置，默认开启）：WARN 日志即推送，供日志采集/看板消费。
 */
@Slf4j
public class LogAlarmChannel implements AlarmChannel {

    @Override
    public String name() {
        return "log";
    }

    @Override
    public boolean enabled(AlarmPushProperties properties) {
        return properties.isLogEnabled();
    }

    @Override
    public String send(AlarmTicketEntity ticket, AlarmPushProperties properties) {
        log.warn("[Alarm] 工单触发 ticketId={} space={} rootCause={} rule={} 当前值={} 阈值={} 状态={}",
                ticket.getTicketId(), ticket.getSpaceId(), ticket.getRootCauseType(), ticket.getTriggerRule(),
                ticket.getCurrentValue(), ticket.getThresholdValue(), ticket.getStatus());
        return "log";
    }
}
