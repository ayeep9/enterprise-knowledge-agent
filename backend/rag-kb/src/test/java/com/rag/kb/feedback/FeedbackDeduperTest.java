package com.rag.kb.feedback;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回流去重窗口（P24 门禁④）。
 */
class FeedbackDeduperTest {

    @Test
    void firstAccepted_secondRejectedInWindow() {
        FeedbackDeduper d = new FeedbackDeduper();
        long now = 1_000_000L;
        assertTrue(d.accept("kb-a", "员工手册 请假", now, 300_000L));
        assertFalse(d.accept("kb-a", "员工手册 请假", now + 1000, 300_000L));
        assertEquals(1, d.size());
    }

    @Test
    void normalizedQuery_dedupesWhitespaceAndCase() {
        FeedbackDeduper d = new FeedbackDeduper();
        long now = 1_000_000L;
        assertTrue(d.accept("kb-a", "  Hello   World ", now, 300_000L));
        assertFalse(d.accept("kb-a", "hello world", now + 10, 300_000L));
    }

    @Test
    void differentKb_notDeduped() {
        FeedbackDeduper d = new FeedbackDeduper();
        long now = 1_000_000L;
        assertTrue(d.accept("kb-a", "同一问句", now, 300_000L));
        assertTrue(d.accept("kb-b", "同一问句", now, 300_000L));
    }

    @Test
    void windowExpired_acceptedAgain() {
        FeedbackDeduper d = new FeedbackDeduper();
        long now = 1_000_000L;
        assertTrue(d.accept("kb-a", "q", now, 1000L));
        assertTrue(d.accept("kb-a", "q", now + 1500, 1000L));
    }

    @Test
    void zeroWindow_disablesDedupe() {
        FeedbackDeduper d = new FeedbackDeduper();
        long now = 1_000_000L;
        assertTrue(d.accept("kb-a", "q", now, 0L));
        assertTrue(d.accept("kb-a", "q", now, 0L));
    }

    @Test
    void blankQuery_fallsBackToPlaceholder() {
        FeedbackDeduper d = new FeedbackDeduper();
        long now = 1_000_000L;
        assertTrue(d.accept("kb-a", null, now, 60_000L));
        assertFalse(d.accept("kb-a", "  ", now + 1, 60_000L));
    }

    @Test
    void clear_resetsKeys() {
        FeedbackDeduper d = new FeedbackDeduper();
        d.accept("kb-a", "q", 1L, 60_000L);
        d.clear();
        assertEquals(0, d.size());
    }
}
