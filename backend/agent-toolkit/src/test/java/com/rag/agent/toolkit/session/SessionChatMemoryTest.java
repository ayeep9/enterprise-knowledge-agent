package com.rag.agent.toolkit.session;

import com.rag.agent.toolkit.config.SessionProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 持久化 ChatMemory 单测（P13 交付物 7）：懒加载、即时可见、落库、清空、开关降级。
 */
class SessionChatMemoryTest {

    private SessionManager manager;

    private SessionProperties properties;

    @BeforeEach
    void setUp() {
        manager = mock(SessionManager.class);
        properties = new SessionProperties();
        when(manager.properties()).thenReturn(properties);
        when(manager.isEnabled()).thenReturn(true);
    }

    @Test
    void loadsHistoryOnceAndKeepsId() {
        when(manager.loadChatMessages(7L, "alice", false)).thenReturn(List.of(
                UserMessage.from("你好"), AiMessage.from("你好，我是助手")));
        SessionChatMemory memory = new SessionChatMemory(manager, 7L, "alice", 50, true);

        assertThat(memory.id()).isEqualTo("7");
        assertThat(memory.messages()).hasSize(2);
        assertThat(memory.messages()).hasSize(2);
        verify(manager, times(1)).loadChatMessages(7L, "alice", false);
    }

    @Test
    void addedMessageIsVisibleImmediatelyAndPersistedAsync() {
        when(manager.loadChatMessages(7L, "alice", false)).thenReturn(List.of());
        SessionChatMemory memory = new SessionChatMemory(manager, 7L, "alice", 50, true);

        memory.add(UserMessage.from("新问题"));

        assertThat(memory.messages()).hasSize(1);
        assertThat(memory.messages().get(0)).isInstanceOf(UserMessage.class);
        verify(manager).appendAsync(eq(7L), eq("alice"), any(ChatMessage.class));
    }

    @Test
    void clearWipesWindowAndDatabase() {
        when(manager.loadChatMessages(7L, "alice", false)).thenReturn(List.of(UserMessage.from("hi")));
        SessionChatMemory memory = new SessionChatMemory(manager, 7L, "alice", 50, true);
        assertThat(memory.messages()).hasSize(1);

        memory.clear();

        assertThat(memory.messages()).isEmpty();
        verify(manager).clearMessages(7L, "alice", false);
    }

    @Test
    void disabledManagerFallsBackToInMemoryOnly() {
        when(manager.isEnabled()).thenReturn(false);
        SessionChatMemory memory = new SessionChatMemory(manager, 7L, "alice", 50, true);

        assertThat(memory.persistent()).isFalse();
        memory.add(UserMessage.from("内存消息"));
        assertThat(memory.messages()).hasSize(1);
        verify(manager, never()).loadChatMessages(any(), any(), eq(false));
        verify(manager, never()).appendAsync(any(), any(), any());
    }
}
