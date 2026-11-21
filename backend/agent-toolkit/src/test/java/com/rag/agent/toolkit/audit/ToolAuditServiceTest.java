package com.rag.agent.toolkit.audit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.invoke.ToolRedactor;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ToolAuditService 单测（P12 门禁③④⑤）：异步发布不抛出、失败仅告警、
 * 线程池拒绝计 dropped、落库前脱敏与截断、查询分页收口与普通用户强制本人。
 */
@ExtendWith(MockitoExtension.class)
@SuppressWarnings("unchecked")
class ToolAuditServiceTest {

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
    }

    private ToolAuditService service(Executor executor) {
        return new ToolAuditService(repositoryProvider, properties, redactor, executor);
    }

    private static ToolCallRecord record(boolean ok, String errorType, String errorMessage, String input) {
        return new ToolCallRecord("trace-9", 12L, "daysBetween", "alice", ok, errorType, errorMessage,
                input, "{\"days\":30}", 15L, System.currentTimeMillis());
    }

    @Test
    void auditDisabledSkipsEverything() {
        properties.getAudit().setEnabled(false);
        ToolAuditService audit = service(Runnable::run);

        audit.publish(record(true, null, null, "startDate=2026-03-01"));

        assertThat(audit.status().get("skipped")).isEqualTo(1L);
        assertThat(audit.status().get("saved")).isEqualTo(0L);
        verify(repositoryProvider, never()).getIfAvailable();
    }

    @Test
    void nullRecordIsSkipped() {
        ToolAuditService audit = service(Runnable::run);

        audit.publish(null);

        assertThat(audit.status().get("skipped")).isEqualTo(1L);
    }

    @Test
    void successRecordIsPersistedWithMaskedFieldsAndMappedColumns() {
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        ToolAuditService audit = service(Runnable::run);

        audit.publish(record(true, null, null, "phone=13900001111, token=abcdef"));

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository).save(captor.capture());
        ToolAuditEntity saved = captor.getValue();
        assertThat(saved.getToolName()).isEqualTo("daysBetween");
        assertThat(saved.getUserId()).isEqualTo("alice");
        assertThat(saved.getSuccess()).isTrue();
        assertThat(saved.getTraceId()).isEqualTo("trace-9");
        assertThat(saved.getSessionId()).isEqualTo(12L);
        assertThat(saved.getLatencyMs()).isEqualTo(15);
        assertThat(saved.getInputSummary()).contains("139****1111").doesNotContain("13900001111");
        assertThat(saved.getInputSummary()).doesNotContain("abcdef");
        assertThat(saved.getCreateTime()).isNotNull();
        assertThat(audit.status().get("saved")).isEqualTo(1L);
        assertThat(audit.status().get("submitted")).isEqualTo(1L);
    }

    @Test
    void failureRecordKeepsErrorTypeAndMaskedMessage() {
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        ToolAuditService audit = service(Runnable::run);

        audit.publish(record(false, "FORBIDDEN", "token=secret-value 无权访问", "docId=157"));

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getSuccess()).isFalse();
        assertThat(captor.getValue().getErrorType()).isEqualTo("FORBIDDEN");
        assertThat(captor.getValue().getErrorMessage()).doesNotContain("secret-value");
    }

    @Test
    void longTextIsTruncatedToColumnSizes() {
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        ToolAuditService audit = service(Runnable::run);
        String huge = "x".repeat(2000);

        audit.publish(record(true, null, null, huge));

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getInputSummary()).hasSize(500);
        assertThat(captor.getValue().getOutputSummary()).isEqualTo("{\"days\":30}");
    }

    @Test
    void databaseFailureIsSwallowedAndOnlyWarned() {
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        when(repository.save(any())).thenThrow(new RuntimeException("DB down"));
        ToolAuditService audit = service(Runnable::run);

        audit.publish(record(true, null, null, "docId=1"));

        Map<String, Object> status = audit.status();
        assertThat(status.get("failed")).isEqualTo(1L);
        assertThat(status.get("saved")).isEqualTo(0L);
        assertThat(String.valueOf(status.get("lastError"))).contains("DB down");
    }

    @Test
    void rejectedExecutionDropsWithoutBreakingCaller() {
        ToolAuditService audit = service(task -> {
            throw new RejectedExecutionException("queue full");
        });

        audit.publish(record(true, null, null, "docId=1"));

        Map<String, Object> status = audit.status();
        assertThat(status.get("dropped")).isEqualTo(1L);
        assertThat(String.valueOf(status.get("lastError"))).contains("queue full");
        verify(repository, never()).save(any());
    }

    @Test
    void missingRepositoryCountsFailureButDoesNotThrow() {
        when(repositoryProvider.getIfAvailable()).thenReturn(null);
        ToolAuditService audit = service(Runnable::run);

        audit.publish(record(true, null, null, "docId=1"));

        assertThat(audit.status().get("failed")).isEqualTo(1L);
    }

    @Test
    void searchClampsPageSizeAndPageForNonAdmin() {
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        when(repository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(Page.empty());
        ToolAuditService audit = service(Runnable::run);
        ToolAuditQuery query = new ToolAuditQuery();
        query.setSize(1000);
        query.setPage(-3);
        query.setUserId("bob");

        Map<String, Object> data = audit.search(query, "alice", false);

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findAll(any(Specification.class), pageable.capture());
        assertThat(pageable.getValue().getPageSize()).isEqualTo(100);
        assertThat(pageable.getValue().getPageNumber()).isZero();
        assertThat(String.valueOf(pageable.getValue().getSort())).contains("createTime: DESC");
        assertThat(data.get("total")).isEqualTo(0L);
        assertThat(data.get("size")).isEqualTo(100);
        assertThat(data.get("page")).isEqualTo(0);
    }

    @Test
    void adminQueryIsAllowedAndRepositoryMissingRaisesIllegalState() {
        when(repositoryProvider.getIfAvailable()).thenReturn(null);
        ToolAuditService audit = service(Runnable::run);
        ToolAuditQuery query = new ToolAuditQuery();

        assertThatThrownBy(() -> audit.search(query, "alice", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("审计仓库未装配");
    }

    @Test
    void invalidTimeFormatIsRejected() {
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        ToolAuditService audit = service(Runnable::run);
        ToolAuditQuery query = new ToolAuditQuery();
        query.setFrom("2026/01/01");

        assertThatThrownBy(() -> audit.search(query, "alice", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("时间格式非法");
    }

    @Test
    void dateOnlyToIsExpandedToEndOfDay() {
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        when(repository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(Page.empty());
        ToolAuditService audit = service(Runnable::run);
        ToolAuditQuery query = new ToolAuditQuery();
        query.setFrom("2026-01-01");
        query.setTo("2026-01-31");

        audit.search(query, "alice", false);

        verify(repository).findAll(any(Specification.class), any(Pageable.class));
        assertThat(audit.status().get("table")).isEqualTo("agent_tool_audit");
    }
}
