package com.rag.kb.diagnose.push;

import com.rag.kb.diagnose.audit.AlarmAuditPublisher;
import com.rag.kb.diagnose.config.AlarmPushProperties;
import com.rag.kb.diagnose.metric.DiagnoseMetrics;
import com.rag.kb.entity.AlarmTicketEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 推送门面单测（P25 门禁①：推送异常不回抛、开关关闭只入库）。 */
class AlarmPushServiceTest {

    private AlarmPushProperties properties;
    private AlarmAuditPublisher audit;
    private DiagnoseMetrics metrics;

    @BeforeEach
    void setUp() {
        properties = new AlarmPushProperties();
        audit = mock(AlarmAuditPublisher.class);
        metrics = mock(DiagnoseMetrics.class);
    }

    @Test
    void returnsSkippedWhenPushDisabled() throws Exception {
        properties.setEnabled(false);
        AlarmChannel channel = mock(AlarmChannel.class);
        AlarmPushService service = new AlarmPushService(properties, List.of(channel), audit, metrics);

        assertEquals(AlarmPushService.SKIPPED, service.push(ticket()));
        verify(channel, never()).send(any(), any());
    }

    @Test
    void returnsPushedForLogChannel() {
        properties.setEnabled(true);
        properties.setLogEnabled(true);
        LogAlarmChannel log = new LogAlarmChannel();
        AlarmPushService service = new AlarmPushService(properties, List.of(log), audit, metrics);

        assertEquals(AlarmPushService.PUSHED, service.push(ticket()));
        verify(audit).onEvent(eq(AlarmAuditPublisher.ALARM_PUSHED), eq("system"), eq(11L), eq("kb-a"),
                anyString(), eq(true), anyString());
    }

    @Test
    void returnsFailedAndAuditsWhenChannelThrows() throws Exception {
        properties.setEnabled(true);
        AlarmChannel broken = mock(AlarmChannel.class);
        when(broken.name()).thenReturn("webhook");
        when(broken.enabled(properties)).thenReturn(true);
        when(broken.send(any(), any())).thenThrow(new IllegalStateException("connect timeout"));
        AlarmPushService service = new AlarmPushService(properties, List.of(broken), audit, metrics);

        assertEquals(AlarmPushService.FAILED, service.push(ticket()));
        verify(metrics).onPushFailed();
        verify(audit).onEvent(eq(AlarmAuditPublisher.ALARM_PUSH_FAILED), eq("system"), eq(11L), eq("kb-a"),
                anyString(), eq(false), anyString());
    }

    @Test
    void returnsSkippedWhenNoChannelEnabled() {
        properties.setEnabled(true);
        properties.setLogEnabled(false);
        AlarmPushService service = new AlarmPushService(properties, List.of(new LogAlarmChannel()), audit, metrics);
        assertEquals(AlarmPushService.SKIPPED, service.push(ticket()));
    }

    private AlarmTicketEntity ticket() {
        AlarmTicketEntity t = new AlarmTicketEntity();
        t.setTicketId(11L);
        t.setSpaceId("kb-a");
        t.setRootCauseType("LOW_RECALL");
        t.setTriggerRule("LOW_RECALL");
        t.setStatus("OPEN");
        return t;
    }
}
