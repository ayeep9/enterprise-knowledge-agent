package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.exception.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P10 门禁⑤：Spring AI 异常 → LangChain4j 异常翻译（不吞错、保留上下文、可脱敏）。
 */
class BridgeExceptionTranslatorTest {

    private BridgeProperties properties() {
        BridgeProperties properties = new BridgeProperties();
        properties.getException().setPassthrough(true);
        return properties;
    }

    @Test
    void timeoutBecomesTimeoutExceptionWithCause() {
        RuntimeException error = new RuntimeException(new java.util.concurrent.TimeoutException("read timed out"));
        RuntimeException translated = new BridgeExceptionTranslator(properties()).translate(error);

        assertTrue(translated instanceof TimeoutException);
        assertNotNull(translated.getCause());
        assertTrue(translated.getMessage().contains("超时"));
    }

    @Test
    void nonTransientBecomesInvalidRequest() {
        RuntimeException translated = new BridgeExceptionTranslator(properties())
                .translate(new NonTransientAiException("400 invalid api key"));

        assertTrue(translated instanceof InvalidRequestException);
        assertTrue(translated.getMessage().contains("400 invalid api key"));
    }

    @Test
    void transientBecomesRetriable() {
        RuntimeException translated = new BridgeExceptionTranslator(properties())
                .translate(new TransientAiException("503 overloaded"));

        assertTrue(translated instanceof RetriableException);
        assertEquals("503 overloaded", translated.getCause().getMessage());
    }

    @Test
    void ioErrorBecomesRetriable() {
        RuntimeException translated = new BridgeExceptionTranslator(properties())
                .translate(new RuntimeException(new IOException("connection reset")));
        assertTrue(translated instanceof RetriableException);
    }

    @Test
    void passthroughFalseHidesDetailButKeepsType() {
        BridgeProperties properties = properties();
        properties.getException().setPassthrough(false);
        RuntimeException translated = new BridgeExceptionTranslator(properties)
                .translate(new IllegalStateException("secret upstream body"));

        assertTrue(translated instanceof LangChain4jException);
        assertNull(translated.getCause());
        assertTrue(translated.getMessage().contains("屏蔽"));
    }

    @Test
    void translatedMessageCarriesUnifiedErrorCode() {
        RuntimeException timeout = new BridgeExceptionTranslator(properties())
                .translate(new RuntimeException(new java.util.concurrent.TimeoutException("read timed out")));
        assertTrue(timeout.getMessage().startsWith("[code=6101 type=MODEL_TIMEOUT category=MODEL] "));

        RuntimeException badRequest = new BridgeExceptionTranslator(properties())
                .translate(new NonTransientAiException("400 invalid api key"));
        assertTrue(badRequest.getMessage().contains("[code=6106 type=MODEL_INVALID_REQUEST category=MODEL]"));

        RuntimeException upstreamDown = new BridgeExceptionTranslator(properties())
                .translate(new TransientAiException("503 overloaded"));
        assertTrue(upstreamDown.getMessage().contains("[code=6105 type=MODEL_UNAVAILABLE category=MODEL]"));
    }

    @Test
    void passthroughFalseStillExposesCode() {
        BridgeProperties properties = properties();
        properties.getException().setPassthrough(false);
        RuntimeException translated = new BridgeExceptionTranslator(properties)
                .translate(new IllegalStateException("secret upstream body"));

        assertTrue(translated.getMessage().startsWith("[code=6199 type=MODEL_UNKNOWN category=MODEL] "));
        assertTrue(translated.getMessage().contains("屏蔽"));
    }

    @Test
    void alreadyTranslatedExceptionReturnedAsIs() {
        LangChain4jException original = new LangChain4jException("app error");
        assertSame(original, new BridgeExceptionTranslator(properties()).translate(original));
    }
}
