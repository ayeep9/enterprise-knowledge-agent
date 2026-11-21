package com.rag.agent.toolkit.session;

import com.rag.agent.toolkit.config.SessionProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * P15 门禁④：流式会话一致性——begin 写 USER、commit 才写 AI、abort 不写。
 */
class SessionStreamWriterTest {

    private SessionManager manager;

    private SessionProperties properties;

    private SessionStreamWriter writer;

    @BeforeEach
    void setUp() {
        manager = mock(SessionManager.class);
        properties = new SessionProperties();
        properties.setEnabled(true);
        properties.setAsyncWrite(false);
        writer = new SessionStreamWriter(manager, properties);
    }

    @Test
    void beginAppendsUserMessageOnly() {
        assertThat(writer.begin(11L, "alice", "请假的流程是什么？")).isTrue();

        ArgumentCaptor<ChatMessage> captor = ArgumentCaptor.forClass(ChatMessage.class);
        verify(manager).append(eq(11L), eq("alice"), captor.capture());
        assertThat(captor.getValue()).isInstanceOf(UserMessage.class);
        assertThat(((UserMessage) captor.getValue()).singleText()).isEqualTo("请假的流程是什么？");
        assertThat(writer.status()).containsEntry("begun", 1L).containsEntry("committed", 0L);
    }

    @Test
    void commitAppendsAiMessageAfterCompletion() {
        writer.begin(11L, "alice", "问题");
        assertThat(writer.commit(11L, "alice", "完整回答")).isTrue();

        ArgumentCaptor<ChatMessage> captor = ArgumentCaptor.forClass(ChatMessage.class);
        verify(manager, org.mockito.Mockito.times(2)).append(eq(11L), eq("alice"), captor.capture());
        assertThat(captor.getAllValues().get(1)).isInstanceOf(AiMessage.class);
        assertThat(((AiMessage) captor.getAllValues().get(1)).text()).isEqualTo("完整回答");
        assertThat(writer.status()).containsEntry("committed", 1L).containsEntry("aborted", 0L);
    }

    @Test
    void abortNeverWritesAiMessage() {
        writer.begin(11L, "alice", "问题");
        writer.abort(11L, "客户端断开");

        verify(manager, never()).append(eq(11L), eq("alice"), any(AiMessage.class));
        verify(manager, never()).appendAsync(anyLong(), anyString(), any());
        assertThat(writer.status()).containsEntry("aborted", 1L).containsEntry("committed", 0L);
    }

    @Test
    void blankReplyIsNotCommitted() {
        assertThat(writer.commit(11L, "alice", "   ")).isFalse();
        verify(manager, never()).append(anyLong(), anyString(), any());
        verify(manager, never()).appendAsync(anyLong(), anyString(), any());
        assertThat(writer.status()).containsEntry("committed", 0L);
    }

    @Test
    void asyncWriteUsesAppendAsync() {
        properties.setAsyncWrite(true);
        writer.begin(11L, "alice", "问题");
        assertThat(writer.commit(11L, "alice", "回答")).isTrue();

        verify(manager).append(eq(11L), eq("alice"), any(UserMessage.class));
        verify(manager).appendAsync(eq(11L), eq("alice"), any(AiMessage.class));
    }

    @Test
    void sessionDisabledSkipsAllWrites() {
        properties.setEnabled(false);

        assertThat(writer.begin(11L, "alice", "问题")).isFalse();
        assertThat(writer.commit(11L, "alice", "回答")).isFalse();
        verify(manager, never()).append(anyLong(), anyString(), any());
        verify(manager, never()).appendAsync(anyLong(), anyString(), any());
    }
}
