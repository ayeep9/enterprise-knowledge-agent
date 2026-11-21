package com.rag.agent.toolkit.audit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.invoke.ToolRedactor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * P15 门禁③⑤：流式审计复用 error_type 字段（工具名 agent-stream），
 * 仅 COMPLETED 成功，INTERRUPTED/FAILED 记状态，开关关闭时整体跳过。
 */
@ExtendWith(MockitoExtension.class)
@SuppressWarnings("unchecked")
class StreamAuditTest {

    @Mock
    private ObjectProvider<ToolAuditRepository> repositoryProvider;

    @Mock
    private ToolAuditRepository repository;

    private ToolProperties properties;

    private ToolRedactor redactor;

    @BeforeEach
    void setUp() {
        properties = new ToolProperties();
        redactor = new ToolRedactor(properties);
        lenient().when(repositoryProvider.getIfAvailable()).thenReturn(repository);
    }

    private ToolAuditService service() {
        return new ToolAuditService(repositoryProvider, properties, redactor, Runnable::run);
    }

    @Test
    void completedStreamIsPersistedAsSuccessfulAgentStream() {
        ToolAuditService audit = service();
        audit.publishStream(StreamAuditEvent.started("t-1", 5L, "alice", "问题原文"));
        audit.publishStream(StreamAuditEvent.completed("t-1", 5L, "alice", "问题原文", "回答全文", 88L));

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository, times(2)).save(captor.capture());
        List<ToolAuditEntity> entities = captor.getAllValues();

        assertThat(entities).extracting(ToolAuditEntity::getToolName).containsOnly("agent-stream");
        assertThat(entities.get(0).getErrorType()).isEqualTo("STREAM_STARTED");
        assertThat(entities.get(0).getSuccess()).isFalse();
        assertThat(entities.get(1).getErrorType()).isNull();
        assertThat(entities.get(1).getSuccess()).isTrue();
        assertThat(entities.get(1).getSessionId()).isEqualTo(5L);
        assertThat(audit.status().get("stream")).isEqualTo(Map.of(
                "started", 1L, "completed", 1L, "interrupted", 0L, "failed", 0L));
    }

    @Test
    void interruptedAndFailedKeepTheirStatus() {
        ToolAuditService audit = service();
        audit.publishStream(StreamAuditEvent.interrupted("t-2", 6L, "bob", "问题", "半个回答", "客户端断开", 12L));
        audit.publishStream(StreamAuditEvent.failed("t-3", 6L, "bob", "问题", "", 6101, "模型超时", 1234L));

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository, times(2)).save(captor.capture());

        assertThat(captor.getAllValues()).extracting(ToolAuditEntity::getErrorType)
                .containsExactly("STREAM_INTERRUPTED", "STREAM_FAILED");
        assertThat(captor.getAllValues()).extracting(ToolAuditEntity::getSuccess)
                .containsExactly(false, false);
        assertThat(audit.status().get("stream")).isEqualTo(Map.of(
                "started", 0L, "completed", 0L, "interrupted", 1L, "failed", 1L));
    }

    @Test
    void sensitiveInputIsMaskedBeforePersisting() {
        ToolAuditService audit = service();
        audit.publishStream(StreamAuditEvent.started("t-4", 7L, "alice", "手机号 13900001111 的问题"));

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getInputSummary()).contains("139****1111").doesNotContain("13900001111");
    }

    @Test
    void auditDisabledSkipsStreamPersistence() {
        properties.getAudit().setEnabled(false);
        ToolAuditService audit = service();
        audit.publishStream(StreamAuditEvent.completed("t-5", 8L, "alice", "问题", "ok", 5L));

        verify(repository, never()).save(any());
        assertThat(audit.status().get("skipped")).isEqualTo(1L);
        assertThat(audit.status().get("stream")).isEqualTo(Map.of(
                "started", 0L, "completed", 1L, "interrupted", 0L, "failed", 0L));
    }

    @Test
    void nullEventIsIgnored() {
        ToolAuditService audit = service();
        audit.publishStream(null);
        verify(repositoryProvider, never()).getIfAvailable();
        assertThat(audit.status().get("skipped")).isEqualTo(0L);
    }
}
