package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.annotation.RagToolParam;
import com.rag.agent.toolkit.audit.ToolAuditEntity;
import com.rag.agent.toolkit.audit.ToolAuditRepository;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.agent.toolkit.obs.ToolCallRecorder;
import com.rag.agent.toolkit.ratelimit.RateLimitRouter;
import com.rag.agent.toolkit.registry.ToolRegistry;
import com.rag.common.context.UserContext;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.context.support.GenericApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 切面 + 审计联动单测（P12 门禁③）：真实 AOP 代理下成功/失败都异步写审计，
 * 审计入库异常不影响工具返回值，审计开关关闭时不产生入库。
 */
@ExtendWith(MockitoExtension.class)
@SuppressWarnings("unchecked")
class ToolInvocationAspectAuditTest {

    @Mock
    private ObjectProvider<ToolAuditRepository> repositoryProvider;

    @Mock
    private ToolAuditRepository repository;

    private GenericApplicationContext context;

    private ToolProperties properties;

    private ToolAuditService auditService;

    private DemoTool proxy;

    @BeforeEach
    void setUp() {
        context = new GenericApplicationContext();
        context.registerBean("auditDemoTool", DemoTool.class);
        context.refresh();

        properties = new ToolProperties();
        ToolRegistry registry = new ToolRegistry(context, properties);
        registry.rescan();
        ToolCallRecorder recorder = new ToolCallRecorder(null);
        ToolRedactor redactor = new ToolRedactor(properties);
        RateLimitRouter router = new RateLimitRouter(new ToolRateLimiter(), () -> null, properties);
        auditService = new ToolAuditService(repositoryProvider, properties, redactor, Runnable::run);

        ToolInvocationAspect aspect = new ToolInvocationAspect(registry, properties,
                new ToolArgumentValidator(), new ToolPermissionEvaluator(null, null),
                router, redactor, recorder, auditService);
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
    void successInvocationIsAuditedWithMaskedInput() {
        UserContext.set("alice");
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);

        assertThat(proxy.echo("13900001111")).isEqualTo("hi 13900001111");

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository).save(captor.capture());
        ToolAuditEntity saved = captor.getValue();
        assertThat(saved.getToolName()).isEqualTo("auditEcho");
        assertThat(saved.getUserId()).isEqualTo("alice");
        assertThat(saved.getSuccess()).isTrue();
        assertThat(saved.getInputSummary()).contains("139****1111").doesNotContain("13900001111");
    }

    @Test
    void failedInvocationIsAuditedWithErrorType() {
        UserContext.set("alice");
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);

        assertThatThrownBy(() -> proxy.echo("BAD"))
                .isInstanceOf(ToolExecutionException.class);

        ArgumentCaptor<ToolAuditEntity> captor = ArgumentCaptor.forClass(ToolAuditEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getSuccess()).isFalse();
        assertThat(captor.getValue().getErrorType()).isEqualTo("INVALID_ARGUMENT");
    }

    @Test
    void auditFailureNeverBreaksToolCall() {
        UserContext.set("alice");
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        when(repository.save(any())).thenThrow(new RuntimeException("DB down"));

        assertThat(proxy.echo("ok")).isEqualTo("hi ok");
        assertThat(auditService.status().get("failed")).isEqualTo(1L);
    }

    @Test
    void auditSwitchOffSkipsPersistence() {
        UserContext.set("alice");
        properties.getAudit().setEnabled(false);

        assertThat(proxy.echo("ok")).isEqualTo("hi ok");

        verify(repository, never()).save(any());
        assertThat(auditService.status().get("skipped")).isEqualTo(1L);
    }

    /** 测试用工具：小写参数 + 手机号入参，便于验证校验失败与脱敏。 */
    public static class DemoTool {

        @Tool("审计演示回显")
        @RagTool(name = "auditEcho")
        public String echo(@P("内容") @RagToolParam(pattern = "[a-z0-9]+", message = "只能小写字母数字") String text) {
            return "hi " + text;
        }
    }
}
