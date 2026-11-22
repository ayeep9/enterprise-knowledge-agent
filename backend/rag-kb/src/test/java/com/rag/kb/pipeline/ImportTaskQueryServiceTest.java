package com.rag.kb.pipeline;

import com.rag.common.BizException;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.pipeline.dto.ImportTaskVO;
import com.rag.kb.repository.KbImportTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P17 任务查询单测（门禁③④）：普通用户仅本人、管理员全量、越权 403、分页上限。
 */
class ImportTaskQueryServiceTest {

    private KbImportTaskRepository taskRepository;
    private KbSpaceGuard guard;
    private ImportAuditPublisher audit;
    private ImportTaskQueryService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        taskRepository = mock(KbImportTaskRepository.class);
        guard = mock(KbSpaceGuard.class);
        audit = mock(ImportAuditPublisher.class);
        service = new ImportTaskQueryService(taskRepository, guard, audit);
    }

    private KbImportTaskEntity task(long id, String owner) {
        KbImportTaskEntity e = new KbImportTaskEntity();
        e.setId(id);
        e.setKbId("kb-" + owner);
        e.setOwnerId(owner);
        e.setFilename("a.txt");
        e.setTraceId("t-" + id);
        e.setStatus(ImportTaskStatus.DEAD);
        e.setErrorType("TimeoutException");
        e.setErrorMsg("模型超时");
        e.setRetryCount(3);
        e.setChunkTotal(8);
        e.setChunkDone(0);
        return e;
    }

    @Test
    @DisplayName("普通用户查询强制 owner=SELF 作用域")
    @SuppressWarnings("unchecked")
    void memberQueryIsSelfScoped() {
        when(guard.isAdmin("alice")).thenReturn(false);
        when(taskRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(task(1, "alice")), PageRequest.of(0, 20), 1));

        Map<String, Object> out = service.list("alice", null, null, null, 0, 20, 100);

        assertEquals("SELF", out.get("scope"));
        assertEquals(1L, out.get("total"));
        verify(taskRepository).findAll(any(Specification.class), any(Pageable.class));
    }

    @Test
    @DisplayName("管理员查询作用域 ALL")
    @SuppressWarnings("unchecked")
    void adminQueryIsAllScoped() {
        when(guard.isAdmin("root")).thenReturn(true);
        when(taskRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(task(1, "alice"), task(2, "bob"))));

        Map<String, Object> out = service.list("root", "kb-alice", "DEAD", "t-1", 0, 20, 100);

        assertEquals("ALL", out.get("scope"));
        assertEquals(2L, out.get("total"));
    }

    @Test
    @DisplayName("分页上限：size 超过 maxSize 被裁剪")
    @SuppressWarnings("unchecked")
    void pageSizeClamped() {
        when(guard.isAdmin("alice")).thenReturn(false);
        when(taskRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(task(1, "alice"))));

        service.list("alice", null, null, null, 0, 500, 50);

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(taskRepository).findAll(any(Specification.class), captor.capture());
        assertEquals(50, captor.getValue().getPageSize());
    }

    @Test
    @DisplayName("越权查询他人任务 → 403 + 审计 DENIED（门禁④）")
    void getOthersTaskDenied() {
        when(taskRepository.findById(9L)).thenReturn(Optional.of(task(9, "bob")));
        when(guard.isAdmin("alice")).thenReturn(false);

        assertThrows(KbAccessDeniedException.class, () -> service.get(9L, "alice"));
        verify(audit).publish(any(), eq("alice"), eq("t-9"), eq(9L), eq("kb-bob"), anyString(), anyLong());
    }

    @Test
    @DisplayName("本人任务可查，字段含失败原因/重试次数/分片数")
    void getOwnTask() {
        when(taskRepository.findById(9L)).thenReturn(Optional.of(task(9, "alice")));
        when(guard.isAdmin("alice")).thenReturn(false);

        ImportTaskVO vo = service.get(9L, "alice");

        assertEquals("DEAD", vo.status());
        assertEquals("模型超时", vo.errorMsg());
        assertEquals(3, vo.retryCount());
        assertEquals(8, vo.chunkTotal());
        assertEquals(true, vo.dead());
    }

    @Test
    @DisplayName("任务不存在 → 业务异常")
    void getMissingTask() {
        when(taskRepository.findById(404L)).thenReturn(Optional.empty());
        assertThrows(BizException.class, () -> service.get(404L, "alice"));
    }
}
