package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ToolRedactor 单测：敏感字段整值掩码、手机号/身份证/密钥文本脱敏、截断（P11 门禁③）。
 */
class ToolRedactorTest {

    @Test
    void masksPhoneIdCardAndSecretAssignments() {
        ToolProperties properties = new ToolProperties();
        ToolRedactor redactor = new ToolRedactor(properties);

        assertThat(redactor.mask("联系 13812341234 即可")).isEqualTo("联系 138****1234 即可");
        assertThat(redactor.mask("身份证 110101199001011234")).isEqualTo("身份证 110101********1234");
        assertThat(redactor.mask("token=abc123")).isEqualTo("token=***");
        assertThat(redactor.mask("password: hunter2")).isEqualTo("password=***");
        assertThat(redactor.mask("普通文本 12345")).isEqualTo("普通文本 12345");
    }

    @Test
    void masksSensitiveFieldNamesAndAnnotatedFieldsEntirely() {
        ToolProperties properties = new ToolProperties();
        ToolRedactor redactor = new ToolRedactor(properties);
        ToolDescriptor descriptor = descriptor();

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("phone", "13812341234");
        args.put("token", "raw-token-value");
        args.put("ownerId", "alice");
        args.put("note", "idcard 110101199001011234 password=hunter2");

        String summary = redactor.summarizeArgs(descriptor, args);

        assertThat(summary).contains("phone=138****1234");
        assertThat(summary).contains("token=***");
        assertThat(summary).contains("ownerId=***");
        assertThat(summary).contains("idcard 110101********1234");
        assertThat(summary).contains("password=***");
        assertThat(summary).doesNotContain("raw-token-value", "hunter2", "110101199001011234", "13812341234");
    }

    @Test
    void truncatesSummaryByConfiguredMaxChars() {
        ToolProperties properties = new ToolProperties();
        properties.getLog().setMaxChars(10);
        ToolRedactor redactor = new ToolRedactor(properties);

        String summary = redactor.summarizeResult("0123456789ABCDEF");

        assertThat(summary).isEqualTo("0123456789…");
        assertThat(summary).hasSize(11);
    }

    @Test
    void emptyArgumentsRenderAsEmptyObject() {
        ToolRedactor redactor = new ToolRedactor(new ToolProperties());
        assertThat(redactor.summarizeArgs(descriptor(), Map.of())).isEqualTo("{}");
    }

    private ToolDescriptor descriptor() {
        try {
            java.lang.reflect.Method method = SampleTools.class.getMethod("call", String.class, String.class, String.class);
            return ToolDescriptor.of(new SampleTools(), SampleTools.class, method,
                    method.getAnnotation(Tool.class), method.getAnnotation(RagTool.class), "sampleTools");
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 测试用工具（ownerId 通过注解声明为脱敏字段）。 */
    static class SampleTools {

        @Tool("脱敏示例")
        @RagTool(name = "redactDemo", redactFields = {"ownerId"})
        public String call(@P("手机号") String phone, @P("所有者") String ownerId, @P("令牌") String token) {
            return phone;
        }
    }
}
