package com.rag.kb.pipeline;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * P17 处理结果单测：outcome 与退避透传。
 */
class ImportResultTest {

    @Test
    @DisplayName("四种终态工厂方法")
    void factoryMethods() {
        assertEquals(ImportResult.ImportOutcome.SUCCESS, ImportResult.success().outcome());
        assertEquals(ImportResult.ImportOutcome.SKIPPED, ImportResult.skipped().outcome());
        ImportResult retry = ImportResult.retry(6000, "TimeoutException");
        assertEquals(ImportResult.ImportOutcome.RETRY, retry.outcome());
        assertEquals(6000, retry.backoffMs());
        assertEquals("PARSE_FAILED", ImportResult.dead("PARSE_FAILED").errorType());
        assertEquals(ImportResult.ImportOutcome.FAILED, ImportResult.failed("X").outcome());
    }
}
