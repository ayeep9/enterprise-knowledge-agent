package com.rag.kb.pipeline.dto;

import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P17 任务视图单测（门禁③）：状态/失败原因/重试次数/分片数/死信标记。
 */
class ImportTaskVOTest {

    private KbImportTaskEntity entity(ImportTaskStatus status) {
        KbImportTaskEntity e = new KbImportTaskEntity();
        e.setId(7L);
        e.setKbId("kb-alice");
        e.setTraceId("trace-7");
        e.setFilename("手册.txt");
        e.setTitle("员工手册");
        e.setStatus(status);
        e.setErrorType("PARSE_FAILED");
        e.setErrorMsg("解析失败：文件损坏");
        e.setRetryCount(2);
        e.setChunkTotal(10);
        e.setChunkDone(6);
        e.setDocId(88L);
        e.setFileSize(1024L);
        e.setCreatedAt(LocalDateTime.of(2026, 11, 22, 10, 0, 0));
        e.setUpdatedAt(LocalDateTime.of(2026, 11, 22, 10, 1, 0));
        e.setFinishedAt(LocalDateTime.of(2026, 11, 22, 10, 2, 0));
        return e;
    }

    @Test
    @DisplayName("死信任务：dead=true，字段完整透出")
    void deadTaskView() {
        ImportTaskVO vo = ImportTaskVO.from(entity(ImportTaskStatus.DEAD));
        assertTrue(vo.dead());
        assertFalse(vo.success());
        assertEquals("DEAD", vo.status());
        assertEquals(2, vo.retryCount());
        assertEquals(10, vo.chunkTotal());
        assertEquals(6, vo.chunkDone());
        assertEquals("2026-11-22 10:02:00", vo.finishedAt());
    }

    @Test
    @DisplayName("成功任务：success=true")
    void successTaskView() {
        ImportTaskVO vo = ImportTaskVO.from(entity(ImportTaskStatus.SUCCESS));
        assertTrue(vo.success());
        assertFalse(vo.dead());
    }

    @Test
    @DisplayName("空时间字段不抛 NPE")
    void nullTimesTolerated() {
        KbImportTaskEntity e = new KbImportTaskEntity();
        e.setStatus(null);
        ImportTaskVO vo = ImportTaskVO.from(e);
        assertEquals(null, vo.status());
        assertEquals(null, vo.createdAt());
    }
}
