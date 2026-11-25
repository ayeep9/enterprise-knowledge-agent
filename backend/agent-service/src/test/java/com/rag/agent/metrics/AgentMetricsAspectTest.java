package com.rag.agent.metrics;

import com.rag.agent.engine.AgentEngineSettings;
import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.ReActLoop;
import com.rag.common.llm.Usage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ============================================================================
 * AgentMetricsAspect 单测（P27 交付物 7）
 * ----------------------------------------------------------------------------
 * 验证两件事：
 *   1. 开关关闭时切面立即放行，不产生任何 meter（门禁：关闭态零埋点）；
 *   2. 开启时以「实际执行结果」的 ENGINE 事件为准打 engine-mode 标签：
 *      配置为 spring-ai-alibaba 但发生回退时，必须记到 self-built（门禁④ 不混算）。
 * ============================================================================
 */
class AgentMetricsAspectTest {

    private SimpleMeterRegistry registry;

    private AgentMetricsSettings settings;

    private AgentEngineSettings engineSettings;

    private AgentMetricsService service;

    private AgentMetricsAspect aspect;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        settings = mock(AgentMetricsSettings.class);
        when(settings.enabled()).thenReturn(true);
        when(settings.windowSeconds()).thenReturn(300L);
        engineSettings = mock(AgentEngineSettings.class);
        when(engineSettings.engineMode()).thenReturn(AgentEngineSettings.MODE_SPRING_AI);
        when(engineSettings.springAiEnabled()).thenReturn(true);
        service = new AgentMetricsService(new TestObjectProvider<>(registry), settings);
        aspect = new AgentMetricsAspect(service, new AgentTraceTags(mock(ApplicationContext.class)), engineSettings);
    }

    @Test
    @DisplayName("开关关闭：切面直接放行，不注册 meter")
    void disabledShortCircuits() throws Throwable {
        when(settings.enabled()).thenReturn(false);
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        MainAgent.MainAgentResult result = result("spring-ai-alibaba");
        when(pjp.proceed()).thenReturn(result);

        Object returned = aspect.aroundRun(pjp);

        assertThat(returned).isSameAs(result);
        verify(pjp).proceed();
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    @DisplayName("开关开启：按实际 ENGINE 事件打标签（回退记 self-built）")
    void tagsActualEngine() throws Throwable {
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.proceed()).thenReturn(result(AgentEngineSettings.MODE_SELF_BUILT));

        aspect.aroundRun(pjp);

        assertThat(registry.get("rag.agent.run")
                .tag("engine-mode", AgentEngineSettings.MODE_SELF_BUILT)
                .tag("outcome", "success")
                .counter().count()).isEqualTo(1.0d);
        // 回退场景下不得出现 spring-ai-alibaba 的计数（未混算）
        assertThat(registry.find("rag.agent.run")
                .tag("engine-mode", AgentEngineSettings.MODE_SPRING_AI)
                .counter()).isNull();
    }

    /** 构造带 ENGINE 事件的编排结果。 */
    private static MainAgent.MainAgentResult result(String engine) {
        ReActLoop.ReActStep engineStep = new ReActLoop.ReActStep("ENGINE",
                Map.of("engine", engine, "fallback", false, "mode", "test"));
        return new MainAgent.MainAgentResult("ok", List.of(engineStep), new Usage(0, 0, 0), null, 10L);
    }

    /** 测试用 ObjectProvider（只返回固定 registry）。 */
    private static final class TestObjectProvider<T> implements org.springframework.beans.factory.ObjectProvider<T> {
        private final T value;

        private TestObjectProvider(T value) {
            this.value = value;
        }

        @Override
        public T getObject(Object... args) {
            return value;
        }

        @Override
        public T getIfAvailable() {
            return value;
        }

        @Override
        public T getIfUnique() {
            return value;
        }

        @Override
        public T getObject() {
            return value;
        }

        @Override
        public java.util.Iterator<T> iterator() {
            return List.of(value).iterator();
        }
    }
}
