package com.rag.bridge.langchain4j.springai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P14 门禁①：baseUrl 路径归一（风格A 带 /v1、风格B 不带 /v1、末尾斜杠、缺 scheme、已写全路径）。
 * <p>关键断言：任何输入下最终地址都不出现 {@code /v1/v1/chat/completions}。</p>
 */
class OpenAiCompatibleUrlResolverTest {

    private final OpenAiCompatibleUrlResolver resolver = new OpenAiCompatibleUrlResolver();

    @Test
    void styleAWithV1DoesNotDuplicate() {
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved =
                resolver.resolve("http://127.0.0.1:11434/v1", true);

        assertEquals("http://127.0.0.1:11434", resolved.baseUrl());
        assertEquals("/v1/chat/completions", resolved.completionsPath());
        assertEquals("/v1/embeddings", resolved.embeddingsPath());
        assertEquals("http://127.0.0.1:11434/v1/chat/completions", resolved.completionsUrl());
        assertTrue(resolved.v1Stripped());
        assertTrue(resolved.compatApplied());
        assertFalse(resolved.completionsUrl().contains("/v1/v1"));
    }

    @Test
    void styleBWithoutV1KeepsBaseUrl() {
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved =
                resolver.resolve("http://127.0.0.1:11434", true);

        assertEquals("http://127.0.0.1:11434", resolved.baseUrl());
        assertEquals("http://127.0.0.1:11434/v1/chat/completions", resolved.completionsUrl());
        assertFalse(resolved.v1Stripped());
        assertFalse(resolved.compatApplied());
    }

    @Test
    void trailingSlashesAreTolerated() {
        assertEquals("http://ollama:11434",
                resolver.resolve("http://ollama:11434/v1/", true).baseUrl());
        assertEquals("http://ollama:11434/v1/chat/completions",
                resolver.resolve("http://ollama:11434///", true).completionsUrl());
        assertEquals("https://api.example.com/v1/chat/completions",
                resolver.resolve("https://api.example.com/v1//", true).completionsUrl());
    }

    @Test
    void missingSchemeIsCompleted() {
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved = resolver.resolve("ollama:11434/v1", true);
        assertEquals("http://ollama:11434", resolved.baseUrl());
        assertEquals("http://ollama:11434/v1/chat/completions", resolved.completionsUrl());
    }

    @Test
    void fullCompletionsPathIsStripped() {
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved =
                resolver.resolve("http://proxy.local/openai/v1/chat/completions", true);
        assertEquals("http://proxy.local/openai", resolved.baseUrl());
        assertEquals("http://proxy.local/openai/v1/chat/completions", resolved.completionsUrl());
        assertTrue(resolved.v1Stripped());
    }

    @Test
    void reverseProxyPrefixIsPreserved() {
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved =
                resolver.resolve("http://gateway.local/openai", true);
        assertEquals("http://gateway.local/openai", resolved.baseUrl());
        assertEquals("http://gateway.local/openai/v1/chat/completions", resolved.completionsUrl());
    }

    @Test
    void versionSegmentInHostIsNotStripped() {
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved =
                resolver.resolve("http://v1.example.com:8080", true);
        assertEquals("http://v1.example.com:8080", resolved.baseUrl());
        assertEquals("http://v1.example.com:8080/v1/chat/completions", resolved.completionsUrl());
    }

    @Test
    void compatDisabledReproducesLegacyDoubleV1() {
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved =
                resolver.resolve("http://127.0.0.1:11434/v1", false);

        assertEquals("http://127.0.0.1:11434/v1", resolved.baseUrl());
        assertEquals("http://127.0.0.1:11434/v1/v1/chat/completions", resolved.completionsUrl());
        assertFalse(resolved.compatApplied());
        assertTrue(resolved.note().contains("旧拼接逻辑"));
    }

    @Test
    void blankBaseUrlIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve("  ", true));
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(null, true));
    }
}
