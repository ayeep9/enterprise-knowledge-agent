package com.rag.agent.toolkit.web;

import com.rag.agent.toolkit.session.SessionAccessDeniedException;
import com.rag.agent.toolkit.session.SessionManager;
import com.rag.agent.toolkit.session.SessionMessageBO;
import com.rag.agent.toolkit.session.SessionVO;
import com.rag.common.repository.UserRepository;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 会话接口单测（P13 门禁④⑤）：MockMvc standalone + mock SessionManager，
 * 覆盖创建/追加校验/越权 403/不存在 404/开关降级 503/模型未就绪 503/对话成功双向落库。
 */
class SessionControllerTest {

    private SessionManager manager;

    private ChatModel model;

    private MockMvc mockMvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        manager = mock(SessionManager.class);
        model = mock(ChatModel.class);
        ObjectProvider<ChatModel> models = mock(ObjectProvider.class);
        ObjectProvider<UserRepository> users = mock(ObjectProvider.class);
        when(models.getIfAvailable()).thenReturn(model);
        when(users.getIfAvailable()).thenReturn(null);
        mockMvc = MockMvcBuilders.standaloneSetup(new SessionController(manager, models, users)).build();
    }

    private static SessionVO vo(long id) {
        return SessionVO.from(new com.rag.agent.toolkit.session.SessionBO(id, "alice", "标题", "ACTIVE",
                0, 0, 0, 0, LocalDateTime.now(), LocalDateTime.now(), null, false, null));
    }

    @Test
    void createReturnsSession() throws Exception {
        when(manager.create(eq("alice"), eq("新会话"))).thenReturn(vo(7L));

        mockMvc.perform(post("/internal/session").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"新会话\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(7))
                .andExpect(jsonPath("$.data.userId").value("alice"));
    }

    @Test
    void appendRejectsBlankText() throws Exception {
        mockMvc.perform(post("/internal/session/7/messages").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"user\",\"text\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verify(manager, never()).append(anyLong(), anyString(), any());
    }

    @Test
    void appendStoresUserMessage() throws Exception {
        when(manager.append(eq(7L), eq("alice"), any())).thenReturn(new SessionMessageBO(1L, 7L, 0,
                "USER", "{}", 2, false, LocalDateTime.now()));

        mockMvc.perform(post("/internal/session/7/messages").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"你好\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.seq").value(0));

        ArgumentCaptor<ChatMessage> captor = ArgumentCaptor.forClass(ChatMessage.class);
        verify(manager).append(eq(7L), eq("alice"), captor.capture());
        assertThat(captor.getValue()).isInstanceOf(UserMessage.class);
        assertThat(((UserMessage) captor.getValue()).singleText()).isEqualTo("你好");
    }

    @Test
    void snapshotMapsCrossUserAccessTo403() throws Exception {
        when(manager.snapshot(eq(7L), anyString(), anyBoolean(), anyInt()))
                .thenThrow(new SessionAccessDeniedException("无权访问会话 7（归属 alice）"));

        mockMvc.perform(get("/internal/session/7"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void snapshotMapsMissingSessionTo404() throws Exception {
        when(manager.snapshot(eq(99L), anyString(), anyBoolean(), anyInt()))
                .thenThrow(new IllegalArgumentException("会话不存在: 99"));

        mockMvc.perform(get("/internal/session/99"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void chatReturns503WhenPersistenceDisabled() throws Exception {
        when(manager.isEnabled()).thenReturn(false);

        mockMvc.perform(post("/internal/session/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":1,\"message\":\"hi\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503));
    }

    @Test
    void chatReturns503WhenModelMissing() throws Exception {
        when(manager.isEnabled()).thenReturn(true);
        ObjectProvider<ChatModel> empty = mock(ObjectProvider.class);
        ObjectProvider<UserRepository> users = mock(ObjectProvider.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new SessionController(manager, empty, users)).build();

        mvc.perform(post("/internal/session/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":1,\"message\":\"hi\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("模型未就绪")));
    }

    @Test
    void chatRequiresSessionId() throws Exception {
        when(manager.isEnabled()).thenReturn(true);

        mockMvc.perform(post("/internal/session/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chatPersistsBothSidesAndReturnsReply() throws Exception {
        when(manager.isEnabled()).thenReturn(true);
        when(manager.loadChatMessages(eq(7L), eq("alice"), eq(false)))
                .thenReturn(List.of(UserMessage.from("上一轮")));
        when(model.chat(anyList())).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from("答复内容")).modelName("mock-model").build());

        mockMvc.perform(post("/internal/session/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":7,\"message\":\"本轮问题\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reply").value("答复内容"))
                .andExpect(jsonPath("$.data.contextMessages").value(2))
                .andExpect(jsonPath("$.data.model").value("mock-model"));

        verify(manager, times(2)).append(eq(7L), eq("alice"), any());
    }

    @Test
    void statusReturnsModuleState() throws Exception {
        when(manager.status()).thenReturn(Map.of("enabled", true, "compressor", "bridge-chat-model"));

        mockMvc.perform(get("/internal/session/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true));
    }

    @Test
    void deleteMapsToSoftDelete() throws Exception {
        when(manager.softDelete(eq(7L), anyString(), anyBoolean())).thenReturn(vo(7L));

        mockMvc.perform(delete("/internal/session/7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        verify(manager).softDelete(eq(7L), anyString(), anyBoolean());
    }
}
