package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.annotation.RagToolParam;
import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import com.rag.agent.toolkit.tools.DateCalcTool;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ToolArgumentValidator 单测：必填/空白/长度/正则/数值边界（P11 门禁③）。
 */
class ToolArgumentValidatorTest {

    private final ToolArgumentValidator validator = new ToolArgumentValidator();

    @Test
    void rejectsMissingRequiredArgument() {
        ToolDescriptor descriptor = descriptor("echo");

        assertThatThrownBy(() -> validator.validate(descriptor, args("count", 5)))
                .isInstanceOf(ToolExecutionException.class)
                .satisfies(ex -> {
                    ToolExecutionException tee = (ToolExecutionException) ex;
                    assertThat(tee.errorType()).isEqualTo(ToolErrorType.INVALID_ARGUMENT);
                    assertThat(tee.getMessage()).contains("缺少必填参数 value");
                });
    }

    @Test
    void rejectsBlankRequiredArgument() {
        ToolDescriptor descriptor = descriptor("echo");

        assertThatThrownBy(() -> validator.validate(descriptor, args("value", "  ", "count", 5)))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("不能为空白");
    }

    @Test
    void rejectsTooLongArgument() {
        ToolDescriptor descriptor = descriptor("echo");

        assertThatThrownBy(() -> validator.validate(descriptor, args("value", "abcd", "count", 5)))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("长度超限");
    }

    @Test
    void rejectsNumberBelowMinimum() {
        ToolDescriptor descriptor = descriptor("echo");

        assertThatThrownBy(() -> validator.validate(descriptor, args("value", "abc", "count", 0)))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("小于下界 1");
    }

    @Test
    void rejectsNumberAboveMaximum() {
        ToolDescriptor descriptor = descriptor("echo");

        assertThatThrownBy(() -> validator.validate(descriptor, args("value", "abc", "count", 11)))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("大于上界 10");
    }

    @Test
    void rejectsValueNotMatchingPattern() throws Exception {
        ToolDescriptor descriptor = descriptorOf(new DateCalcTool(), DateCalcTool.class,
                DateCalcTool.class.getMethod("daysBetween", String.class, String.class));

        assertThatThrownBy(() -> validator.validate(descriptor,
                args("startDate", "2026/01/01", "endDate", "2026-01-31")))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("日期格式必须为 yyyy-MM-dd");
    }

    @Test
    void acceptsValidArgumentsAndOptionalNull() {
        ToolDescriptor required = descriptor("echo");
        assertThatCode(() -> validator.validate(required, args("value", "abc", "count", 10)))
                .doesNotThrowAnyException();

        ToolDescriptor optional = descriptor("optional");
        Map<String, Object> nullOptional = new LinkedHashMap<>();
        nullOptional.put("n", null);
        assertThatCode(() -> validator.validate(optional, nullOptional)).doesNotThrowAnyException();
    }

    private ToolDescriptor descriptor(String methodName) {
        try {
            for (java.lang.reflect.Method method : SampleTools.class.getDeclaredMethods()) {
                if (method.getName().equals(methodName)) {
                    return descriptorOf(new SampleTools(), SampleTools.class, method);
                }
            }
            throw new IllegalStateException("method not found: " + methodName);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private ToolDescriptor descriptorOf(Object bean, Class<?> type, java.lang.reflect.Method method) {
        return ToolDescriptor.of(bean, type, method,
                method.getAnnotation(Tool.class), method.getAnnotation(RagTool.class), "sampleTools");
    }

    private Map<String, Object> args(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    /** 测试用工具集。 */
    static class SampleTools {

        @Tool("示例回显")
        @RagTool(name = "sampleEcho")
        public String echo(@P("值") @RagToolParam(maxLength = 3) String value,
                           @P("数量") @RagToolParam(min = 1, max = 10) Integer count) {
            return value;
        }

        @Tool("可选参数")
        @RagTool(name = "sampleOptional")
        public String optional(@P(value = "可选数量", required = false) @RagToolParam(min = 0) Integer n) {
            return "ok";
        }
    }
}
