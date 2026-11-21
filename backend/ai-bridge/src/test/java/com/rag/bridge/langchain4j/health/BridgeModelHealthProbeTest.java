package com.rag.bridge.langchain4j.health;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;

import java.net.ConnectException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P14 门禁②：模型健康探针（up / 超时不阻塞 / 鉴权失败 / 连接拒绝 / 关闭 / Bean 缺失 / 超时 clamp）。
 * <p>全部使用 Mock ChatModel，不依赖 Ollama。</p>
 */
class BridgeModelHealthProbeTest {

    /** 模拟 Spring Web 的 401 异常（仅类名 + 消息参与分类）。 */
    public static class HttpClientErrorException extends RuntimeException {
        public HttpClientErrorException(String message) {
            super(message);
        }
    }

    private BridgeProperties properties() {
        BridgeProperties properties = new BridgeProperties();
        properties.getModel().setBaseUrl("http://127.0.0.1:11434/v1");
        properties.getProbe().setTimeoutMs(1000L);
        return properties;
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<ChatModel> providerOf(ChatModel model) {
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);
        return provider;
    }

    private ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Test
    void upModelReportsUpWithNormalizedUrl() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response("pong"));

        try (BridgeModelHealthProbe probe = new BridgeModelHealthProbe(providerOf(model), properties())) {
            ModelProbeResult result = probe.probe();

            assertTrue(result.enabled());
            assertTrue(result.up());
            assertEquals("up", result.status());
            assertEquals(0, result.code());
            assertEquals("OK", result.type());
            assertEquals("http://127.0.0.1:11434/v1/chat/completions", result.finalUrl());
            assertFalse(result.finalUrl().contains("/v1/v1"));
            assertTrue(result.message().contains("pong"));
            assertEquals(1L, result.totalProbes());
            assertEquals(1L, result.upProbes());
            assertEquals(0L, result.downProbes());
        }
    }

    @Test
    void slowModelTimesOutWithoutBlockingCaller() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            Thread.sleep(3_000L);
            return response("too late");
        });

        long start = System.nanoTime();
        try (BridgeModelHealthProbe probe = new BridgeModelHealthProbe(providerOf(model), properties())) {
            ModelProbeResult result = probe.probe(150L);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

            assertFalse(result.up());
            assertEquals("down", result.status());
            assertEquals(6101, result.code());
            assertEquals("MODEL_TIMEOUT", result.type());
            assertEquals(150L, result.timeoutMs());
            assertTrue(elapsedMs < 2_000L, "探针应在超时后立即返回，实际耗时 " + elapsedMs + "ms");
        }
    }

    @Test
    void authFailureMapsToAuthCode() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class)))
                .thenThrow(new HttpClientErrorException("401 Unauthorized: invalid api key"));

        try (BridgeModelHealthProbe probe = new BridgeModelHealthProbe(providerOf(model), properties())) {
            ModelProbeResult result = probe.probe();

            assertFalse(result.up());
            assertEquals(6102, result.code());
            assertEquals("MODEL_AUTH_FAILED", result.type());
            assertEquals("ERROR", result.alertLevel());
        }
    }

    @Test
    void connectionRefusedMapsToUnavailable() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class)))
                .thenThrow(new RuntimeException(new ConnectException("Connection refused")));

        try (BridgeModelHealthProbe probe = new BridgeModelHealthProbe(providerOf(model), properties())) {
            ModelProbeResult result = probe.probe();

            assertFalse(result.up());
            assertEquals(6105, result.code());
            assertEquals("MODEL_UNAVAILABLE", result.type());
            assertTrue(result.retryable());
        }
    }

    @Test
    void disabledProbeDoesNotCallModel() {
        ChatModel model = mock(ChatModel.class);
        BridgeProperties properties = properties();
        properties.getProbe().setEnabled(false);

        try (BridgeModelHealthProbe probe = new BridgeModelHealthProbe(providerOf(model), properties)) {
            ModelProbeResult result = probe.probe();

            assertFalse(result.enabled());
            assertFalse(result.up());
            assertEquals("disabled", result.status());
            assertEquals(6202, result.code());
            assertEquals("BRIDGE_PROBE_DISABLED", result.type());
            verify(model, never()).call(any(Prompt.class));
        }
    }

    @Test
    void missingChatModelReportsUnavailable() {
        BridgeProperties properties = properties();
        try (BridgeModelHealthProbe probe = new BridgeModelHealthProbe(providerOf(null), properties)) {
            ModelProbeResult result = probe.probe();

            assertFalse(result.up());
            assertEquals(6105, result.code());
            assertTrue(result.message().contains("未装配"));
        }
    }

    @Test
    void timeoutIsClampedToSafeRange() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response("pong"));

        try (BridgeModelHealthProbe probe = new BridgeModelHealthProbe(providerOf(model), properties())) {
            assertEquals(100L, probe.probe(1L).timeoutMs());
            assertEquals(60_000L, probe.probe(999_999L).timeoutMs());
        }
    }
}
