package com.rag.kb.diagnose.push;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.diagnose.config.AlarmPushProperties;
import com.rag.kb.entity.AlarmTicketEntity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Webhook 告警渠道（预留对接 IM）：POST JSON 到配置地址，非 2xx 视为失败。
 * 地址为空或开关关闭时不发送；异常由 AlarmPushService 捕获并记审计。
 */
public class WebhookAlarmChannel implements AlarmChannel {

    private final ObjectMapper objectMapper;

    private final HttpClient httpClient;

    public WebhookAlarmChannel(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @Override
    public String name() {
        return "webhook";
    }

    @Override
    public boolean enabled(AlarmPushProperties properties) {
        return properties.isWebhookEnabled()
                && properties.getWebhookUrl() != null && !properties.getWebhookUrl().isBlank();
    }

    @Override
    public String send(AlarmTicketEntity ticket, AlarmPushProperties properties) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "kb-alarm");
        payload.put("ticketId", ticket.getTicketId());
        payload.put("spaceId", ticket.getSpaceId());
        payload.put("expId", ticket.getExpId());
        payload.put("strategySig", ticket.getStrategySig());
        payload.put("rootCauseType", ticket.getRootCauseType());
        payload.put("triggerRule", ticket.getTriggerRule());
        payload.put("threshold", ticket.getThresholdValue());
        payload.put("currentValue", ticket.getCurrentValue());
        payload.put("status", ticket.getStatus());
        payload.put("detail", ticket.getHandleNote() == null ? ticket.getTriggerRule() : ticket.getHandleNote());
        String body = objectMapper.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(properties.getWebhookUrl()))
                .timeout(Duration.ofMillis(properties.effectiveTimeoutMs()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("webhook HTTP " + response.statusCode());
        }
        return "webhook:" + response.statusCode();
    }
}
