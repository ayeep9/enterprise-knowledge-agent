package com.rag.kb.evaluation.sample;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 采样去重单测（P23 交付物 10：去重）。
 */
class SampleDeduperTest {

    @Test
    void acceptsFirstThenRejectsWithinWindow() {
        SampleDeduper deduper = new SampleDeduper();
        assertTrue(deduper.accept("kb-a|query|baseline|baseline", 1_000L, 60_000L));
        assertFalse(deduper.accept("kb-a|query|baseline|baseline", 2_000L, 60_000L));
        assertEquals(1, deduper.size());
    }

    @Test
    void acceptsAgainAfterWindowElapsed() {
        SampleDeduper deduper = new SampleDeduper();
        assertTrue(deduper.accept("k", 1_000L, 5_000L));
        assertTrue(deduper.accept("k", 6_000L, 5_000L));
    }

    @Test
    void differentKeysAreIndependent() {
        SampleDeduper deduper = new SampleDeduper();
        assertTrue(deduper.accept("k1", 1_000L, 60_000L));
        assertTrue(deduper.accept("k2", 1_000L, 60_000L));
        assertEquals(2, deduper.size());
    }

    @Test
    void zeroWindowDisablesDedup() {
        SampleDeduper deduper = new SampleDeduper();
        assertTrue(deduper.accept("k", 1_000L, 0L));
        assertTrue(deduper.accept("k", 1_000L, 0L));
        assertEquals(0, deduper.size());
    }

    @Test
    void nullKeyIsRejected() {
        SampleDeduper deduper = new SampleDeduper();
        assertFalse(deduper.accept(null, 1_000L, 60_000L));
    }

    @Test
    void clearResetsState() {
        SampleDeduper deduper = new SampleDeduper();
        assertTrue(deduper.accept("k", 1_000L, 60_000L));
        deduper.clear();
        assertEquals(0, deduper.size());
        assertTrue(deduper.accept("k", 2_000L, 60_000L));
    }
}
