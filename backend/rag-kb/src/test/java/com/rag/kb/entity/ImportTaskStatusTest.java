package com.rag.kb.entity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P17 状态机单测：终态判定与活跃集合。
 */
class ImportTaskStatusTest {

    @Test
    @DisplayName("终态仅 SUCCESS/FAILED/DEAD")
    void terminalOnlyForFinalStates() {
        assertTrue(ImportTaskStatus.SUCCESS.terminal());
        assertTrue(ImportTaskStatus.FAILED.terminal());
        assertTrue(ImportTaskStatus.DEAD.terminal());
        assertFalse(ImportTaskStatus.PENDING.terminal());
        assertFalse(ImportTaskStatus.UPLOADED.terminal());
        assertFalse(ImportTaskStatus.PARSING.terminal());
        assertFalse(ImportTaskStatus.CHUNKING.terminal());
        assertFalse(ImportTaskStatus.EMBEDDING.terminal());
    }

    @Test
    @DisplayName("活跃集合用于并发上限统计，不含终态")
    void activeExcludesTerminal() {
        assertTrue(ImportTaskStatus.ACTIVE.contains(ImportTaskStatus.PENDING));
        assertTrue(ImportTaskStatus.ACTIVE.contains(ImportTaskStatus.EMBEDDING));
        assertFalse(ImportTaskStatus.ACTIVE.contains(ImportTaskStatus.SUCCESS));
        assertFalse(ImportTaskStatus.ACTIVE.contains(ImportTaskStatus.DEAD));
    }
}
