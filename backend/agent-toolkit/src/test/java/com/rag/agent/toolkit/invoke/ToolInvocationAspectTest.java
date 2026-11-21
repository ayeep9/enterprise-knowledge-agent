package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.annotation.RagToolParam;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.agent.toolkit.obs.ToolCallRecorder;
import com.rag.agent.toolkit.registry.ToolRegistry;
import com.rag.agent.toolkit.tools.DateCalcTool;
import com.rag.common.context.UserContext;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.context.support.GenericApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ToolInvocationAspect 单测：参数校验 → 权限 → 限流 → 埋点 的真实代理链路（P11 门禁③④）。
 */
class ToolInvocationAspectTest {

    private GenericApplicationContext context;

    private ToolProperties properties;

    private ToolRegistry registry;

    private ToolCallRecorder recorder;

    private DemoTool proxy;

    @BeforeEach
    void setUp() {
        context = new GenericApplicationContext();
        context.registerBean("demoTool", DemoTool.class);
        context.refresh();

        properties = new ToolProperties();
        registry = new ToolRegistry(context, properties);
        registry.rescan();
        recorder = new ToolCallRecorder(null);

        ToolInvocationAspect aspect = new ToolInvocationAspect(registry, properties,
                new ToolArgumentValidator(), new ToolPermissionEvaluator(null, null),
                new ToolRateLimiter(), new ToolRedactor(properties), recorder);
        AspectJProxyFactory factory = new AspectJProxyFactory(context.getBean(DemoTool.class));
        factory.addAspect(aspect);
        proxy = factory.getProxy();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
        context.close();
    }

    @Test
    void passesThroughOriginalReturnValueAndRecordsSuccess() {
        UserContext.set("alice");

        assertThat(proxy.echo("bob")).isEqualTo("hi bob");

        assertThat(recorder.recent(10)).hasSize(1);
        assertThat(recorder.recent(1).get(0).ok()).isTrue();
        assertThat(recorder.recent(1).get(0).tool()).isEqualTo("demoEcho");
        assertThat(recorder.recent(1).get(0).user()).isEqualTo("alice");
    }

    @Test
    void blocksUserOutsideWhitelist() {
        UserContext.set("bob");

        assertThatThrownBy(() -> proxy.echo("bob"))
                .isInstanceOf(ToolExecutionException.class)
                .satisfies(ex -> assertThat(((ToolExecutionException) ex).errorType())
                        .isEqualTo(ToolErrorType.FORBIDDEN));
        assertThat(recorder.recent(1).get(0).ok()).isFalse();
        assertThat(recorder.recent(1).get(0).errorType()).isEqualTo("FORBIDDEN");
    }

    @Test
    void blocksInvalidArgumentBeforeInvocation() {
        UserContext.set("alice");

        assertThatThrownBy(() -> proxy.echo("BOB"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("只能小写字母");
        assertThat(recorder.recent(1).get(0).errorType()).isEqualTo("INVALID_ARGUMENT");
    }

    @Test
    void enforcesPerUserRateLimit() {
        UserContext.set("alice");
        assertThat(proxy.echo("a")).isEqualTo("hi a");
        assertThat(proxy.echo("b")).isEqualTo("hi b");

        assertThatThrownBy(() -> proxy.echo("c"))
                .isInstanceOf(ToolExecutionException.class)
                .satisfies(ex -> assertThat(((ToolExecutionException) ex).errorType())
                        .isEqualTo(ToolErrorType.RATE_LIMITED));
    }

    @Test
    void blocksToolDisabledByNacosConfig() {
        UserContext.set("alice");
        ToolProperties.ToolConfig config = new ToolProperties.ToolConfig();
        config.setEnabled(false);
        properties.getTools().put("demoEcho", config);

        assertThatThrownBy(() -> proxy.echo("bob"))
                .isInstanceOf(ToolExecutionException.class)
                .satisfies(ex -> assertThat(((ToolExecutionException) ex).errorType())
                        .isEqualTo(ToolErrorType.TOOL_DISABLED));
    }

    @Test
    void blocksAllToolsWhenMasterSwitchOff() {
        UserContext.set("alice");
        properties.setEnabled(false);

        assertThatThrownBy(() -> proxy.echo("bob"))
                .isInstanceOf(ToolExecutionException.class)
                .satisfies(ex -> assertThat(((ToolExecutionException) ex).errorType())
                        .isEqualTo(ToolErrorType.TOOL_DISABLED));
    }

    @Test
    void nonRegisteredAnnotatedMethodIsNotIntercepted() {
        // DateCalcTool 未注册进当前容器 → 不在注册中心，切面应直接放行
        assertThat(new DateCalcTool().daysBetween("2026-01-01", "2026-01-31")).contains("\"days\":30");
    }

    /** 测试用工具。 */
    public static class DemoTool {

        @Tool("演示回显")
        @RagTool(name = "demoEcho", allowedUsers = {"alice"}, rateLimitPerMinute = 2)
        public String echo(@P("名字") @RagToolParam(pattern = "[a-z]+", message = "只能小写字母") String name) {
            return "hi " + name;
        }
    }
}
