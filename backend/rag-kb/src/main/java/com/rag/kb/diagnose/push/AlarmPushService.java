package com.rag.kb.diagnose.push;

import com.rag.kb.diagnose.audit.AlarmAuditPublisher;
import com.rag.kb.diagnose.config.AlarmPushProperties;
import com.rag.kb.diagnose.metric.DiagnoseMetrics;
import com.rag.kb.entity.AlarmTicketEntity;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 告警推送门面 AlarmPushService（P25 交付物 4）
 * ----------------------------------------------------------------------------
 * 依次调用启用的渠道（日志 / Webhook）。任一渠道失败只记审计 + 指标，绝不回抛，
 * 保证「工单已入库」不被推送故障回滚；push.enabled=false 时整体跳过（只入库）。
 * ============================================================================
 */
@Slf4j
public class AlarmPushService {

    /** 推送状态：已推送。 */
    public static final String PUSHED = "PUSHED";
    /** 推送状态：全部失败。 */
    public static final String FAILED = "FAILED";
    /** 推送状态：开关关闭/无渠道。 */
    public static final String SKIPPED = "SKIPPED";

    private final AlarmPushProperties properties;

    private final List<AlarmChannel> channels;

    private final AlarmAuditPublisher audit;

    private final DiagnoseMetrics metrics;

    public AlarmPushService(AlarmPushProperties properties, List<AlarmChannel> channels,
                            AlarmAuditPublisher audit, DiagnoseMetrics metrics) {
        this.properties = properties;
        this.channels = channels;
        this.audit = audit;
        this.metrics = metrics;
    }

    /**
     * 推送工单。
     *
     * @param ticket 工单
     * @return 推送状态 PUSHED/FAILED/SKIPPED
     */
    public String push(AlarmTicketEntity ticket) {
        if (!properties.isEnabled()) {
            log.debug("[Alarm] 推送总开关关闭，仅入库 ticketId={}", ticket.getTicketId());
            return SKIPPED;
        }
        List<String> ok = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (AlarmChannel channel : channels) {
            if (!channel.enabled(properties)) {
                continue;
            }
            try {
                ok.add(channel.name() + ":" + channel.send(ticket, properties));
            } catch (Exception e) {
                failed.add(channel.name() + ":" + e.getMessage());
                if (metrics != null) {
                    metrics.onPushFailed();
                }
                audit.onEvent(AlarmAuditPublisher.ALARM_PUSH_FAILED, "system", ticket.getTicketId(),
                        ticket.getSpaceId(), "push-" + ticket.getTicketId(), false,
                        channel.name() + " 推送失败: " + e.getMessage());
                log.warn("[Alarm] 推送失败 ticketId={} channel={} err={}",
                        ticket.getTicketId(), channel.name(), e.getMessage());
            }
        }
        if (ok.isEmpty() && failed.isEmpty()) {
            return SKIPPED;
        }
        if (ok.isEmpty()) {
            return FAILED;
        }
        audit.onEvent(AlarmAuditPublisher.ALARM_PUSHED, "system", ticket.getTicketId(), ticket.getSpaceId(),
                "push-" + ticket.getTicketId(), true, "channels=" + ok);
        return PUSHED;
    }
}
