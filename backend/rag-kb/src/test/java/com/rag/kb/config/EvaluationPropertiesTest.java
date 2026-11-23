package com.rag.kb.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评估配置 clamp 单测（P23 门禁⑥：比例/上限越界不炸链路）。
 */
class EvaluationPropertiesTest {

    @Test
    void defaultsMatchContract() {
        EvaluationProperties props = new EvaluationProperties();
        assertFalse(props.isEnabled());
        assertTrue(props.isAnnotationEnabled());
        assertEquals(0.1, props.effectiveSampleRate(), 1e-9);
        assertEquals(512, props.effectiveQueueSize());
        assertEquals(2000, props.effectiveMaxSamplesPerKb());
        assertEquals(5, props.effectiveTopChunks());
        assertEquals(50, props.effectiveMaxPageSize());
        assertEquals(5_000, props.effectiveExportMaxRows());
    }

    @Test
    void clampsSampleRate() {
        EvaluationProperties props = new EvaluationProperties();
        props.setSampleRate(5.0);
        assertEquals(1.0, props.effectiveSampleRate(), 1e-9);
        props.setSampleRate(-1.0);
        assertEquals(0.0, props.effectiveSampleRate(), 1e-9);
        props.setSampleRate(Double.NaN);
        assertEquals(0.0, props.effectiveSampleRate(), 1e-9);
        props.setSampleRate(0.5);
        assertEquals(0.5, props.effectiveSampleRate(), 1e-9);
    }

    @Test
    void clampsQueueSize() {
        EvaluationProperties props = new EvaluationProperties();
        props.setQueueSize(0);
        assertEquals(1, props.effectiveQueueSize());
        props.setQueueSize(999_999);
        assertEquals(100_000, props.effectiveQueueSize());
    }

    @Test
    void clampsPageTopChunksAndExportRows() {
        EvaluationProperties props = new EvaluationProperties();
        props.setMaxPageSize(500);
        assertEquals(200, props.effectiveMaxPageSize());
        props.setMaxPageSize(0);
        assertEquals(1, props.effectiveMaxPageSize());
        props.setSampleTopChunks(0);
        assertEquals(1, props.effectiveTopChunks());
        props.setSampleTopChunks(99);
        assertEquals(50, props.effectiveTopChunks());
        props.setExportMaxRows(0);
        assertEquals(1, props.effectiveExportMaxRows());
        props.setExportMaxRows(999_999);
        assertEquals(50_000, props.effectiveExportMaxRows());
    }

    @Test
    void dedupWindowConvertsToMillisAndNeverNegative() {
        EvaluationProperties props = new EvaluationProperties();
        assertEquals(60_000L, props.dedupWindowMs());
        props.setDedupWindowSeconds(0);
        assertEquals(0L, props.dedupWindowMs());
        props.setDedupWindowSeconds(-5);
        assertEquals(0L, props.dedupWindowMs());
    }

    @Test
    void negativeMaxSamplesMeansUnlimited() {
        EvaluationProperties props = new EvaluationProperties();
        props.setMaxSamplesPerKb(-1);
        assertEquals(0, props.effectiveMaxSamplesPerKb());
    }
}
