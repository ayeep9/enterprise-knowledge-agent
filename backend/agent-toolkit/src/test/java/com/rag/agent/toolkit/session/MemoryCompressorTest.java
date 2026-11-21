package com.rag.agent.toolkit.session;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MemoryCompressor 单测（P13 门禁③）：成功、空输出、异常、超时降级。
 */
class MemoryCompressorTest {

    private static final List<ChatMessage> HISTORY = List.of(UserMessage.from("请假的流程是什么？"),
            AiMessage.from("需在 OA 提交请假单。"));

    @Test
    @SuppressWarnings("unchecked")
    void compressesHistoryAndTrimsToLimit() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(anyString())).thenReturn("用户询问请假流程，答复为 OA 提交并由主管审批。");
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);
        MemoryCompressor compressor = new MemoryCompressor(provider);

        CompressResult result = compressor.compress(HISTORY, 8);

        assertThat(result.success()).isTrue();
        assertThat(result.summary()).hasSize(8);
        assertThat(result.inputMessages()).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void blankSummaryDegrades() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(anyString())).thenReturn("   ");
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);

        CompressResult result = new MemoryCompressor(provider).compress(HISTORY, 100);

        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("空摘要");
    }

    @Test
    @SuppressWarnings("unchecked")
    void modelExceptionDegradesWithoutThrowing() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(anyString())).thenThrow(new IllegalStateException("connection refused"));
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);

        CompressResult result = new MemoryCompressor(provider).compress(HISTORY, 100);

        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("connection refused");
    }

    @Test
    @SuppressWarnings("unchecked")
    void timeoutDegradesInsteadOfBlockingMainConversation() throws Exception {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(anyString())).thenAnswer(invocation -> {
            Thread.sleep(3000L);
            return "迟到的摘要";
        });
        ObjectProvider<ChatModel> models = mock(ObjectProvider.class);
        when(models.getIfAvailable()).thenReturn(model);
        AtomicBoolean shutdown = new AtomicBoolean(false);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ObjectProvider<java.util.concurrent.Executor> executors = mock(ObjectProvider.class);
        when(executors.getIfAvailable()).thenReturn(executor);
        try {
            MemoryCompressor compressor = new MemoryCompressor(models, executors);
            long start = System.currentTimeMillis();
            CompressResult result = compressor.compress(HISTORY, 100, 300);
            long elapsed = System.currentTimeMillis() - start;

            assertThat(result.success()).isFalse();
            assertThat(result.error()).contains("压缩超时");
            assertThat(elapsed).isLessThan(1500L);
        } finally {
            executor.shutdownNow();
            shutdown.set(true);
        }
        assertThat(shutdown.get()).isTrue();
    }
}
