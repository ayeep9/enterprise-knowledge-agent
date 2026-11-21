package com.rag.agent.toolkit.session;

import com.rag.agent.toolkit.config.SessionProperties;
import dev.langchain4j.memory.ChatMemory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ChatMemoryProvider 单测（P13 门禁④）：数字 ID 绑定持久化、开关关闭退化内存。
 */
class SessionChatMemoryProviderTest {

    private SessionManager manager;

    @BeforeEach
    void setUp() {
        manager = mock(SessionManager.class);
        when(manager.properties()).thenReturn(new SessionProperties());
        when(manager.isEnabled()).thenReturn(true);
    }

    @Test
    void parsesNumericIdsOnly() {
        assertThat(SessionChatMemoryProvider.parse(12L)).isEqualTo(12L);
        assertThat(SessionChatMemoryProvider.parse("34")).isEqualTo(34L);
        assertThat(SessionChatMemoryProvider.parse("default")).isNull();
        assertThat(SessionChatMemoryProvider.parse(null)).isNull();
    }

    @Test
    void numericIdGetsPersistentMemory() {
        ChatMemory memory = new SessionChatMemoryProvider(manager).get(99L);

        assertThat(memory).isInstanceOf(SessionChatMemory.class);
        assertThat(((SessionChatMemory) memory).persistent()).isTrue();
        assertThat(memory.id()).isEqualTo("99");
    }

    @Test
    void disabledSwitchFallsBackToMemoryWindow() {
        when(manager.isEnabled()).thenReturn(false);

        ChatMemory memory = new SessionChatMemoryProvider(manager).get(99L);

        assertThat(memory).isNotInstanceOf(SessionChatMemory.class);
        assertThat(memory.id()).isEqualTo("99");
    }

    @Test
    void nonNumericIdFallsBackToMemoryWindow() {
        ChatMemory memory = new SessionChatMemoryProvider(manager).get("default");

        assertThat(memory).isNotInstanceOf(SessionChatMemory.class);
    }
}
