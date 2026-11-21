package com.rag.common.error;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P14 门禁③：统一异常码分类（模型/工具/会话/参数），保证日志、返回体、审计同构。
 */
public class AiErrorCodeMapperTest {

    /** 模拟 Spring Web 的 4xx 异常（仅类名 + 消息参与映射，不引入 web 依赖）。 */
    public static class HttpClientErrorException extends RuntimeException {
        public HttpClientErrorException(String message) {
            super(message);
        }
    }

    /** 模拟 Spring AI 可重试异常。 */
    public static class TransientAiException extends RuntimeException {
        public TransientAiException(String message) {
            super(message);
        }
    }

    /** 模拟 P11 工具异常（反射读取 errorType().code()）。 */
    public static class ToolExecutionException extends RuntimeException {
        private final Object errorType;

        public ToolExecutionException(Object errorType, String message) {
            super(message);
            this.errorType = errorType;
        }

        public Object errorType() {
            return errorType;
        }
    }

    /** 模拟 P11 ToolErrorType。 */
    public static class FakeToolErrorType {
        private final String code;

        public FakeToolErrorType(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    @Test
    void nullMapsToUnknown() {
        assertEquals(AiErrorCodeEnum.MODEL_UNKNOWN, AiErrorCodeMapper.classify(null));
    }

    @Test
    void aiErrorCodeExceptionKeepsItsOwnCode() {
        AiErrorCodeException error = new AiErrorCodeException(AiErrorCodeEnum.SESSION_EXPIRED, "会话已过期: 3");
        assertSame(AiErrorCodeEnum.SESSION_EXPIRED, AiErrorCodeMapper.classify(error));
    }

    @Test
    void timeoutMapsToModelTimeout() {
        assertEquals(AiErrorCodeEnum.MODEL_TIMEOUT,
                AiErrorCodeMapper.classify(new TimeoutException("read timed out")));
        assertEquals(AiErrorCodeEnum.MODEL_TIMEOUT,
                AiErrorCodeMapper.classify(new SocketTimeoutException("Read timed out")));
    }

    @Test
    void connectionErrorsMapToUnavailable() {
        assertEquals(AiErrorCodeEnum.MODEL_UNAVAILABLE,
                AiErrorCodeMapper.classify(new ConnectException("Connection refused")));
        assertEquals(AiErrorCodeEnum.MODEL_UNAVAILABLE,
                AiErrorCodeMapper.classify(new RuntimeException(new IOException("connection reset"))));
    }

    @Test
    void httpStatusMapsToStableCodes() {
        assertEquals(AiErrorCodeEnum.MODEL_AUTH_FAILED,
                AiErrorCodeMapper.classify(new HttpClientErrorException("401 Unauthorized: invalid api key")));
        assertEquals(AiErrorCodeEnum.MODEL_AUTH_FAILED,
                AiErrorCodeMapper.classify(new HttpClientErrorException("403 Forbidden")));
        assertEquals(AiErrorCodeEnum.MODEL_NOT_FOUND,
                AiErrorCodeMapper.classify(new HttpClientErrorException("404 Not Found: /v1/v1/chat/completions")));
        assertEquals(AiErrorCodeEnum.MODEL_RATE_LIMITED,
                AiErrorCodeMapper.classify(new TransientAiException("429 Too Many Requests")));
        assertEquals(AiErrorCodeEnum.MODEL_UNAVAILABLE,
                AiErrorCodeMapper.classify(new TransientAiException("503 Service Unavailable")));
        assertEquals(AiErrorCodeEnum.MODEL_INVALID_REQUEST,
                AiErrorCodeMapper.classify(new HttpClientErrorException("400 Bad Request")));
    }

    @Test
    void toolExceptionMapsByReflectedErrorType() {
        assertEquals(AiErrorCodeEnum.TOOL_FORBIDDEN, AiErrorCodeMapper.classify(
                new ToolExecutionException(new FakeToolErrorType("FORBIDDEN"), "无权访问文档 157")));
        assertEquals(AiErrorCodeEnum.TOOL_RATE_LIMITED, AiErrorCodeMapper.classify(
                new ToolExecutionException(new FakeToolErrorType("RATE_LIMITED"), "调用过于频繁")));
        assertEquals(AiErrorCodeEnum.TOOL_INVALID_ARGUMENT, AiErrorCodeMapper.classify(
                new ToolExecutionException(null, "工具入参非法：startDate 格式错误")));
        assertEquals(AiErrorCodeEnum.TOOL_BUSINESS_ERROR, AiErrorCodeMapper.classify(
                new ToolExecutionException(null, "未知错误")));
    }

    @Test
    void sessionMessagesMapToSessionCodes() {
        assertEquals(AiErrorCodeEnum.SESSION_NOT_FOUND,
                AiErrorCodeMapper.classify(new IllegalStateException("会话不存在: 9")));
        assertEquals(AiErrorCodeEnum.SESSION_EXPIRED,
                AiErrorCodeMapper.classify(new IllegalStateException("会话已过期: 3")));
        assertEquals(AiErrorCodeEnum.SESSION_FORBIDDEN,
                AiErrorCodeMapper.classify(new IllegalStateException("无权访问会话 1")));
        assertEquals(AiErrorCodeEnum.SESSION_COMPRESS_DEGRADED,
                AiErrorCodeMapper.classify(new IllegalStateException("压缩超时(1000ms)，已降级为不压缩")));
    }

    @Test
    void legacyAuditTypeCanBeReversed() {
        assertEquals(AiErrorCodeEnum.TOOL_INVALID_ARGUMENT, AiErrorCodeMapper.fromLegacyType("INVALID_ARGUMENT"));
        assertEquals(AiErrorCodeEnum.TOOL_FORBIDDEN, AiErrorCodeMapper.fromLegacyType("FORBIDDEN"));
        assertEquals(AiErrorCodeEnum.TOOL_RATE_LIMITED, AiErrorCodeMapper.fromLegacyType("rate_limited"));
        assertNull(AiErrorCodeMapper.fromLegacyType("NOT_A_TYPE"));
        assertNull(AiErrorCodeMapper.fromLegacyType(" "));
    }

    @Test
    void catalogIsStableAndComplete() {
        Set<Integer> codes = new HashSet<>();
        for (AiErrorCodeEnum item : AiErrorCodeEnum.values()) {
            assertTrue(item.getCode() >= 6000 && item.getCode() <= 6999, "code 必须落在 6xxx: " + item);
            assertTrue(codes.add(item.getCode()), "code 重复: " + item);
            assertNotNull(item.getType());
            assertNotNull(item.getCategory());
            assertSame(item, AiErrorCodeEnum.of(item.getCode()));
            assertEquals(item.getCode(), item.toView().get("code"));
        }
        List<Map<String, Object>> catalog = AiErrorCodeEnum.catalog();
        assertEquals(AiErrorCodeEnum.values().length, catalog.size());
        assertEquals(6101, AiErrorCodeEnum.MODEL_TIMEOUT.getCode());
        assertEquals("MODEL_TIMEOUT", AiErrorCodeEnum.MODEL_TIMEOUT.getType());
        assertTrue(AiErrorCodeEnum.MODEL_TIMEOUT.isRetryable());
        assertEquals("INFO", AiErrorCodeEnum.BRIDGE_PROBE_DISABLED.getAlertLevel());
    }

    @Test
    void classifiesWebClientResponseSubclassByFullClassName() {
        // WebClientResponseException$InternalServerError 的 SimpleName 不含 WebClientResponse，
        // 按全限定名判定后 500 应归到 6105 而非 6199。
        org.springframework.web.reactive.function.client.WebClientResponseException ex =
                org.springframework.web.reactive.function.client.WebClientResponseException.create(
                        500, "Internal Server Error", null, null, null);
        assertEquals(AiErrorCodeEnum.MODEL_UNAVAILABLE, AiErrorCodeMapper.classify(ex));
    }
}
