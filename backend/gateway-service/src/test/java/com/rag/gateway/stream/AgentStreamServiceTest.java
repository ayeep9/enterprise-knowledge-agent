package com.rag.gateway.stream;

import com.rag.agent.toolkit.audit.StreamAuditEvent;
import com.rag.agent.toolkit.audit.StreamAuditStatus;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.session.SessionManager;
import com.rag.agent.toolkit.session.SessionStreamWriter;
import com.rag.bridge.langchain4j.config.BridgeProperties;
import com.rag.bridge.langchain4j.stream.SseAgentStreamAdapter;
import com.rag.bridge.langchain4j.stream.StreamProperties;
import com.rag.bridge.langchain4j.stream.StreamRouteProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P15 门禁④⑤：完成才写 AI 消息、失败/前置校验不写、审计状态与 P14 错误码透传。
 */
class AgentStreamServiceTest {

    private SessionManager sessions;
    private SessionStreamWriter writer;
    private ToolAuditService audit;
    private StreamProperties streamProperties;
    private StreamDebugRecorder debugRecorder;
    private SseAgentStreamAdapter adapter;

    @BeforeEach
    void setUp() {
        sessions = mock(SessionManager.class);
        writer = mock(SessionStreamWriter.class);
        audit = mock(ToolAuditService.class);
        streamProperties = new StreamProperties();
        debugRecorder = new StreamDebugRecorder(new StreamRouteProperties());
        streamProperties.setThrottleEnabled(false);
        adapter = new SseAgentStreamAdapter(streamProperties);
        lenient().when(sessions.loadChatMessages(anyLong(), anyString(), anyBoolean())).thenReturn(List.of());
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        lenient().when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private AgentStreamService service(StreamingChatModel model) {
        return new AgentStreamService(provider(adapter), provider(model), provider((BridgeProperties) null),
                sessions, writer, provider(audit), streamProperties, debugRecorder, new GracefulSseRegistry());
    }

    private static StreamingChatModel completingModel() {
        return new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                handler.onPartialResponse("完整");
                handler.onPartialResponse("回答");
                handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("完整回答")).build());
            }
        };
    }

    @Test
    void completionWritesAiMessageAndMarksAuditCompleted() {
        service(completingModel()).open("alice", 9L, "你好");

        verify(writer).begin(9L, "alice", "你好");
        verify(writer).commit(9L, "alice", "完整回答");
        verify(writer, never()).abort(anyLong(), anyString());

        ArgumentCaptor<StreamAuditEvent> captor = ArgumentCaptor.forClass(StreamAuditEvent.class);
        verify(audit, org.mockito.Mockito.times(2)).publishStream(captor.capture());
        assertThat(captor.getAllValues()).extracting(StreamAuditEvent::status)
                .containsExactly(StreamAuditStatus.STREAM_STARTED, StreamAuditStatus.STREAM_COMPLETED);
        assertThat(captor.getAllValues().get(1).outputSummary()).isEqualTo("完整回答");
    }

    @Test
    void failureDoesNotWriteAiMessageAndKeepsErrorCode() {
        StreamingChatModel failing = new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                handler.onError(new IllegalStateException("model down"));
            }
        };
        service(failing).open("alice", 9L, "你好");

        verify(writer).begin(9L, "alice", "你好");
        verify(writer, never()).commit(anyLong(), anyString(), anyString());
        verify(writer).abort(eq(9L), anyString());

        ArgumentCaptor<StreamAuditEvent> captor = ArgumentCaptor.forClass(StreamAuditEvent.class);
        verify(audit, org.mockito.Mockito.times(2)).publishStream(captor.capture());
        StreamAuditEvent failed = captor.getAllValues().get(1);
        assertThat(failed.status()).isEqualTo(StreamAuditStatus.STREAM_FAILED);
        assertThat(failed.code()).isNotNull();
    }

    @Test
    void preflightDeniedDoesNotBeginSessionWrite() {
        when(sessions.loadChatMessages(anyLong(), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("无权访问会话 9"));

        service(completingModel()).open("bob", 9L, "偷看");

        verify(writer, never()).begin(anyLong(), anyString(), anyString());
        verify(writer, never()).commit(anyLong(), anyString(), anyString());
        verify(audit, never()).publishStream(any());
    }

    @Test
    void historyIsPassedIntoStreamRequest() {
        when(sessions.loadChatMessages(anyLong(), anyString(), anyBoolean()))
                .thenReturn(List.of(dev.langchain4j.data.message.UserMessage.from("历史问题")));
        AtomicReference<ChatRequest> seen = new AtomicReference<>();
        StreamingChatModel capturing = new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                seen.set(chatRequest);
                handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
            }
        };
        service(capturing).open("alice", 9L, "新问题");

        List<ChatMessage> messages = seen.get().messages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(1)).isInstanceOf(dev.langchain4j.data.message.UserMessage.class);
    }

    @Test
    void adapterMissingEmitsModelUnavailableWithoutSessionWrite() {
        AgentStreamService service = new AgentStreamService(provider((SseAgentStreamAdapter) null),
                provider((StreamingChatModel) null), provider((BridgeProperties) null), sessions, writer,
                provider(audit), streamProperties, debugRecorder, new GracefulSseRegistry());

        service.open("alice", 9L, "你好");

        verify(writer, never()).begin(anyLong(), anyString(), anyString());
        verify(audit, never()).publishStream(any());
    }
}