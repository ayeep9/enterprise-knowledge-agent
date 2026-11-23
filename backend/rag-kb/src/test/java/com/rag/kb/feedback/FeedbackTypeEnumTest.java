package com.rag.kb.feedback;

import com.rag.kb.feedback.model.FeedbackTypeEnum;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 反馈类型枚举（P24）：五值、正负判定、大小写/别名容错。
 */
class FeedbackTypeEnumTest {

    @Test
    void fiveTypes_withLabels() {
        assertEquals(5, FeedbackTypeEnum.values().length);
        assertEquals("有用", FeedbackTypeEnum.THUMB_UP.label());
        assertEquals("无关", FeedbackTypeEnum.IRRELEVANT.label());
        assertEquals("幻觉", FeedbackTypeEnum.HALLUCINATION.label());
        assertEquals("答案不全", FeedbackTypeEnum.INCOMPLETE.label());
        assertEquals("文档错误", FeedbackTypeEnum.DOC_ERROR.label());
    }

    @Test
    void onlyThumbUp_isPositive() {
        assertFalse(FeedbackTypeEnum.THUMB_UP.negative());
        for (FeedbackTypeEnum t : FeedbackTypeEnum.values()) {
            if (t != FeedbackTypeEnum.THUMB_UP) {
                assertTrue(t.negative(), t + " 应为负向");
            }
        }
    }

    @Test
    void from_isCaseInsensitiveAndTrims() {
        assertEquals(FeedbackTypeEnum.HALLUCINATION, FeedbackTypeEnum.from(" hallucination "));
        assertEquals(FeedbackTypeEnum.INCOMPLETE, FeedbackTypeEnum.from("Incomplete"));
    }

    @Test
    void from_invalidOrBlank_returnsNull() {
        // 非法值返回 null，由服务层统一抛 FEEDBACK_INVALID(2019)，避免解析期抛栈
        assertNull(FeedbackTypeEnum.from("nope"));
        assertNull(FeedbackTypeEnum.from(null));
        assertNull(FeedbackTypeEnum.from("   "));
        assertNull(FeedbackTypeEnum.from(""));
    }
}
