package com.rag.gateway.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * P30：流式脱敏边界安全组件单测（跨 chunk 的敏感串必须整体掩码）。
 */
class StreamingMaskSupportTest {

    @Test
    void masksPhoneSplitAcrossChunks() {
        StreamingMaskSupport support = new StreamingMaskSupport(true);
        StringBuilder out = new StringBuilder();
        for (String token : new String[] {"我的手机号是138", "1234", "5678，请联系"}) {
            out.append(support.accept(token));
        }
        out.append(support.flush());
        String text = out.toString();
        assertTrue(text.contains("138****5678"), text);
        assertFalse(text.contains("13812345678"), text);
    }

    @Test
    void flushEmitsHeldTail() {
        StreamingMaskSupport support = new StreamingMaskSupport(true);
        assertEquals("尾号", support.accept("尾号1381234"));
        assertTrue(support.hasPending());
        assertEquals("1381234", support.flush());
        assertFalse(support.hasPending());
    }

    @Test
    void disabledModePassesThrough() {
        StreamingMaskSupport support = new StreamingMaskSupport(false);
        assertEquals("电话13812345678", support.accept("电话13812345678"));
        assertEquals("", support.flush());
        assertEquals("邮箱a@b.com", support.maskText("邮箱a@b.com"));
    }

    @Test
    void maskTextMasksWholeTextWhenEnabled() {
        StreamingMaskSupport support = new StreamingMaskSupport(true);
        assertEquals("139****1111", support.maskText("13900001111"));
        assertEquals("z***@example.com", support.maskText("zhao@example.com"));
    }

    @Test
    void holdTailLengthCountsSensitiveTail() {
        assertEquals(0, StreamingMaskSupport.holdTailLength(""));
        assertEquals(10, StreamingMaskSupport.holdTailLength("abc1381234"));
        assertEquals(0, StreamingMaskSupport.holdTailLength("abc，"));
        assertEquals(3, StreamingMaskSupport.holdTailLength("a@b"));
    }
}
