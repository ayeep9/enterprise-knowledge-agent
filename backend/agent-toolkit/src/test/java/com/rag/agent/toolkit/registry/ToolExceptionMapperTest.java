package com.rag.agent.toolkit.registry;

import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ToolExceptionMapper / ToolExecutionException 单测：异常分类与错误 JSON 契约（P11 门禁⑤）。
 */
class ToolExceptionMapperTest {

    @Test
    void keepsStandardToolExceptionUnchanged() {
        ToolExecutionException origin = new ToolExecutionException("demo", ToolErrorType.FORBIDDEN, "无权限");
        assertThat(ToolExceptionMapper.map("demo", origin)).isSameAs(origin);
    }

    @Test
    void mapsIllegalArgumentToInvalidArgument() {
        ToolExecutionException mapped = ToolExceptionMapper.map("demo", new IllegalArgumentException("bad json"));
        assertThat(mapped.toolName()).isEqualTo("demo");
        assertThat(mapped.errorType()).isEqualTo(ToolErrorType.INVALID_ARGUMENT);
        assertThat(mapped.getMessage()).contains("bad json");
    }

    @Test
    void mapsNestedTimeoutToDownstreamTimeout() {
        ToolExecutionException mapped = ToolExceptionMapper.map("demo",
                new RuntimeException("tool failed", new SocketTimeoutException("read timed out")));
        assertThat(mapped.errorType()).isEqualTo(ToolErrorType.DOWNSTREAM_TIMEOUT);
        assertThat(mapped.errorType().retryable()).isTrue();

        assertThat(ToolExceptionMapper.map("demo", new TimeoutException("wait timeout")).errorType())
                .isEqualTo(ToolErrorType.DOWNSTREAM_TIMEOUT);
    }

    @Test
    void mapsBizExceptionToBusinessError() {
        ToolExecutionException mapped = ToolExceptionMapper.map("demo",
                new BizException(ErrorCode.DOC_NOT_FOUND, "docId=1 不存在"));
        assertThat(mapped.errorType()).isEqualTo(ToolErrorType.BUSINESS_ERROR);
        assertThat(mapped.getMessage()).contains("docId=1 不存在");
    }

    @Test
    void mapsUnknownExceptionToBusinessErrorWithClassName() {
        ToolExecutionException mapped = ToolExceptionMapper.map("demo", new IllegalStateException());
        assertThat(mapped.errorType()).isEqualTo(ToolErrorType.BUSINESS_ERROR);
        assertThat(mapped.getMessage()).contains("IllegalStateException");
    }

    @Test
    void errorJsonIsSingleLineAndEscaped() {
        ToolExecutionException ex = new ToolExecutionException("demo\"tool",
                ToolErrorType.INVALID_ARGUMENT, "参数含有\"引号\"和\n换行");
        String json = ex.toJson();

        assertThat(json).startsWith("{\"ok\":false,\"tool\":\"demo\\\"tool\"");
        assertThat(json).contains("\"type\":\"INVALID_ARGUMENT\"").contains("\"retryable\":false");
        assertThat(json).doesNotContain("\n");
        assertThat(json).endsWith("}}");
    }
}
