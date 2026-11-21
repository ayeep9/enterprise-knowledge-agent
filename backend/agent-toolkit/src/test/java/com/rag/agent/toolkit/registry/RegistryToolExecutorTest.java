package com.rag.agent.toolkit.registry;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.invoke.ToolInvocationAspect;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P13 门禁⑤：RegistryToolExecutor 把 memoryId（= agent_session.id）写入 MDC，
 * 工具调用审计即可自动关联会话；调用结束必须恢复原 MDC 值。
 */
class RegistryToolExecutorTest {

    private final SessionAwareTool bean = new SessionAwareTool();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    private ToolDescriptor descriptor() throws Exception {
        Method method = SessionAwareTool.class.getMethod("whoAmI");
        return ToolDescriptor.of(bean, SessionAwareTool.class, method,
                method.getAnnotation(Tool.class), method.getAnnotation(RagTool.class), "sessionAwareTool");
    }

    @Test
    @DisplayName("数字 memoryId 写入 MDC，工具执行期可见会话 ID")
    void exposesSessionIdDuringExecution() throws Exception {
        String result = new RegistryToolExecutor(descriptor())
                .execute(ToolExecutionRequest.builder().name("whoAmI").arguments("{}").build(), 42L);
        assertThat(result).isEqualTo("42");
        assertThat(MDC.get(ToolInvocationAspect.MDC_SESSION)).isNull();
    }

    @Test
    @DisplayName("字符串 memoryId 同样解析；结束后 MDC 恢复为调用前的值")
    void restoresPreviousMdcValue() throws Exception {
        MDC.put(ToolInvocationAspect.MDC_SESSION, "7");
        new RegistryToolExecutor(descriptor())
                .execute(ToolExecutionRequest.builder().name("whoAmI").arguments("{}").build(), "99");
        assertThat(MDC.get(ToolInvocationAspect.MDC_SESSION)).isEqualTo("7");
    }

    @Test
    @DisplayName("不可解析的 memoryId 不影响既有 MDC")
    void ignoresUnparsableMemoryId() throws Exception {
        new RegistryToolExecutor(descriptor())
                .execute(ToolExecutionRequest.builder().name("whoAmI").arguments("{}").build(), "not-a-number");
        assertThat(MDC.get(ToolInvocationAspect.MDC_SESSION)).isNull();
        assertThat(bean.seen).isNull();
    }

    /** 读取 MDC 的示例工具。 */
    static class SessionAwareTool {

        String seen;

        @Tool("读取当前会话 ID（测试用）")
        @RagTool(name = "whoAmI", description = "读取当前会话 ID")
        public String whoAmI() {
            seen = MDC.get(ToolInvocationAspect.MDC_SESSION);
            return seen;
        }
    }
}
