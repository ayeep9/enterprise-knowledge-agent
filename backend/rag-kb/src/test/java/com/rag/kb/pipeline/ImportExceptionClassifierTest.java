package com.rag.kb.pipeline;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P17 异常分类单测（门禁②）：可重试 vs 不可重试、errorType 落库分类。
 */
class ImportExceptionClassifierTest {

    private final ImportExceptionClassifier classifier = new ImportExceptionClassifier();

    @Test
    @DisplayName("模型超时/网络类异常可重试")
    void retryableForTransientErrors() {
        assertTrue(classifier.retryable(new java.util.concurrent.TimeoutException("embedding timeout")));
        assertTrue(classifier.retryable(new IllegalStateException("向量化结果数量与分片不一致")));
        assertTrue(classifier.retryable(new IOException("milvus temporary unavailable")));
    }

    @Test
    @DisplayName("文件损坏/格式非法（ImportNonRetryableException 包着 IOException）不可重试")
    void notRetryableForBrokenFile() {
        ImportNonRetryableException broken =
                new ImportNonRetryableException("PARSE_FAILED", "解析失败: 文件损坏", new IOException("bad zip"));
        assertFalse(classifier.retryable(broken));
        assertEquals("PARSE_FAILED", classifier.errorType(broken));
    }

    @Test
    @DisplayName("业务侧解析/参数错误（BizException）不可重试")
    void notRetryableForBizErrors() {
        assertFalse(classifier.retryable(new BizException(ErrorCode.DOC_PARSE_FAILED, "x")));
        assertFalse(classifier.retryable(new BizException(ErrorCode.BAD_REQUEST, "x")));
        assertFalse(classifier.retryable(new BizException(ErrorCode.FILE_TYPE_NOT_ALLOWED, "x")));
        assertTrue(classifier.retryable(new BizException(ErrorCode.MILVUS_UNAVAILABLE, "x")));
    }

    @Test
    @DisplayName("参数非法（IllegalArgumentException）不可重试")
    void notRetryableForIllegalArgument() {
        assertFalse(classifier.retryable(new IllegalArgumentException("bad arg")));
    }

    @Test
    @DisplayName("errorType 分类：BizException → BIZ_<code>，未知异常 → 简单类名")
    void errorTypeNaming() {
        assertEquals("BIZ_1001", classifier.errorType(new BizException(ErrorCode.BAD_REQUEST, "x")));
        assertEquals("IllegalStateException", classifier.errorType(new IllegalStateException("x")));
        assertTrue(classifier.errorType(new RuntimeException("x")).length() <= 64);
    }

    @Test
    @DisplayName("describe 截断到 1000 字符，空 message 退化为类名")
    void describeTruncates() {
        String msg = "x".repeat(1200);
        assertEquals(1000, classifier.describe(new RuntimeException(msg)).length());
        assertTrue(classifier.describe(new RuntimeException()).contains("RuntimeException"));
    }
}
