package com.rag.kb.feedback;

import com.rag.kb.feedback.config.FeedbackProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 反馈配置默认值与边界收敛（P24）。
 */
class FeedbackPropertiesTest {

    @Test
    void defaults_matchP24Contract() {
        FeedbackProperties p = new FeedbackProperties();
        assertTrue(p.isEnabled());
        assertTrue(p.isReflowEnabled());
        assertEquals(300, p.effectiveDedupeWindowSeconds());
        assertEquals(20, p.effectiveDailyLimit());
        assertEquals(256, p.effectiveQueueSize());
        assertEquals(3, p.effectiveMaxRetries());
        assertEquals(200L, p.effectiveRetryBackoffMs());
        assertTrue(p.isEditorReflowOnly());
        assertEquals(500, p.effectiveMaxRemarkLength());
        assertEquals(5, p.effectiveTopChunks());
        assertEquals(50, p.effectiveMaxPageSize());
    }

    @Test
    void queueSize_andRetries_areClamped() {
        FeedbackProperties p = new FeedbackProperties();
        p.setQueueSize(0);
        assertEquals(1, p.effectiveQueueSize());
        p.setQueueSize(999_999);
        assertEquals(100_000, p.effectiveQueueSize());
        p.setMaxRetries(-5);
        assertEquals(0, p.effectiveMaxRetries());
        p.setMaxRetries(99);
        assertEquals(10, p.effectiveMaxRetries());
    }

    @Test
    void dedupeWindowMs_zeroWhenDisabled() {
        FeedbackProperties p = new FeedbackProperties();
        p.setDedupeWindowSeconds(0);
        assertEquals(0L, p.dedupeWindowMs());
        assertEquals(0, p.effectiveDedupeWindowSeconds());
        p.setDedupeWindowSeconds(5);
        assertEquals(5000L, p.dedupeWindowMs());
    }

    @Test
    void dailyLimit_zeroMeansUnlimited() {
        FeedbackProperties p = new FeedbackProperties();
        p.setDailyReflowLimitPerKb(0);
        assertEquals(0, p.effectiveDailyLimit());
        p.setDailyReflowLimitPerKb(-1);
        assertEquals(0, p.effectiveDailyLimit());
    }

    @Test
    void switches_canBeTurnedOff() {
        FeedbackProperties p = new FeedbackProperties();
        p.setEnabled(false);
        p.setReflowEnabled(false);
        p.setEditorReflowOnly(false);
        assertFalse(p.isEnabled());
        assertFalse(p.isReflowEnabled());
        assertFalse(p.isEditorReflowOnly());
    }
}
