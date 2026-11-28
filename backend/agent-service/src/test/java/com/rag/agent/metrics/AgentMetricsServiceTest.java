package com.rag.agent.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Iterator;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ============================================================================
 * AgentMetricsService 单测（P27 交付物 7）
 * ----------------------------------------------------------------------------
 * 覆盖三条验收要求：
 *   1. 指标标签校验：engine-mode / mode / outcome / tool-name 标签正确落盘；
 *   2. 开关关闭时埋点不生效：不注册 meter、不写窗口；
 *   3. 双引擎 tag 隔离：两引擎计数独立累加，切换计数只在真正切换时 +1。
 * 使用 SimpleMeterRegistry（内存实现），不依赖 Prometheus 运行时。
 * ============================================================================
 */
class AgentMetricsServiceTest {

    private SimpleMeterRegistry registry;

    private AgentMetricsSettings settings;

    private AgentMetricsService service;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        settings = mock(AgentMetricsSettings.class);
        when(settings.enabled()).thenReturn(true);
        when(settings.windowSeconds()).thenReturn(300L);
        when(settings.dashboardUrl()).thenReturn("/grafana/d/rag-agent-dual-engine");
        service = new AgentMetricsService(provider(registry), settings);
    }

    @Test
    @DisplayName("开关开启：引擎调用写入 engine-mode/mode/outcome 标签与耗时直方图")
    void recordsRunWithEngineTags() {
        service.recordRun(AgentEngineSettingsNames.SPRING_AI, "spring-ai-alibaba", true, 1200L);
        service.recordRun(AgentEngineSettingsNames.SPRING_AI, "spring-ai-alibaba", false, 800L);

        assertThat(registry.get("rag.agent.run")
                .tag("engine-mode", AgentEngineSettingsNames.SPRING_AI)
                .tag("mode", "spring-ai-alibaba")
                .tag("outcome", "success")
                .counter().count()).isEqualTo(1.0d);
        assertThat(registry.get("rag.agent.run")
                .tag("engine-mode", AgentEngineSettingsNames.SPRING_AI)
                .tag("outcome", "failure")
                .counter().count()).isEqualTo(1.0d);
        assertThat(registry.get("rag.agent.run.duration")
                .tag("engine-mode", AgentEngineSettingsNames.SPRING_AI)
                .timer().count()).isEqualTo(2L);
    }

    @Test
    @DisplayName("开关开启：工具调用写入 tool-name/engine-mode 标签")
    void recordsToolWithTags() {
        service.recordTool("knowledge_retrieval", AgentEngineSettingsNames.SPRING_AI, true, 42L);

        assertThat(registry.get("rag.agent.tool.calls")
                .tag("tool-name", "knowledge_retrieval")
                .tag("engine-mode", AgentEngineSettingsNames.SPRING_AI)
                .tag("outcome", "success")
                .counter().count()).isEqualTo(1.0d);
        assertThat(registry.get("rag.agent.tool.duration")
                .tag("tool-name", "knowledge_retrieval")
                .timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("P30 工具埋点：space 维度落盘，失败单独累计错误类型")
    void recordsToolSpaceAndErrorType() {
        service.recordTool("knowledge_retrieval", AgentEngineSettingsNames.SPRING_AI, "kb-9", false, 15L);
        service.recordToolError("knowledge_retrieval", AgentEngineSettingsNames.SPRING_AI, "kb-9",
                "TimeoutException");

        assertThat(registry.get("rag.agent.tool.calls")
                .tag("tool-name", "knowledge_retrieval")
                .tag("space", "kb-9")
                .tag("outcome", "failure")
                .counter().count()).isEqualTo(1.0d);
        assertThat(registry.get("rag.agent.tool.errors")
                .tag("tool-name", "knowledge_retrieval")
                .tag("space", "kb-9")
                .tag("error-type", "TimeoutException")
                .counter().count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("P30 工具埋点：旧 4 参入口 space 归一为 unknown，不破坏既有调用")
    void legacyRecordToolUsesUnknownSpace() {
        service.recordTool("delete_doc", AgentEngineSettingsNames.SELF_BUILT, true, 10L);

        assertThat(registry.get("rag.agent.tool.calls")
                .tag("tool-name", "delete_doc")
                .tag("space", "unknown")
                .counter().count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("开关关闭：不注册任何 meter、窗口为空（零埋点）")
    void disabledProducesNoMeters() {
        when(settings.enabled()).thenReturn(false);

        service.recordRun(AgentEngineSettingsNames.SPRING_AI, "spring-ai-alibaba", true, 100L);
        service.recordTool("delete_doc", AgentEngineSettingsNames.SPRING_AI, false, 10L);
        service.recordApproval("approved");
        service.recordSnapshot("pending");

        assertThat(registry.getMeters()).isEmpty();
        assertThat(service.windowStats()).isEmpty();
        assertThat(service.enabled()).isFalse();
    }

    @Test
    @DisplayName("双引擎隔离：两引擎计数各自累加，切换计数只在切换时 +1")
    void isolatesEnginesAndCountsSwitch() {
        service.recordRun(AgentEngineSettingsNames.SPRING_AI, "spring-ai-alibaba", true, 100L);
        service.recordRun(AgentEngineSettingsNames.SPRING_AI, "spring-ai-alibaba", true, 200L);
        service.recordRun(AgentEngineSettingsNames.SELF_BUILT, "self-built", true, 300L);
        service.recordRun(AgentEngineSettingsNames.SELF_BUILT, "self-built", true, 400L);

        assertThat(registry.get("rag.agent.run")
                .tag("engine-mode", AgentEngineSettingsNames.SPRING_AI)
                .tag("outcome", "success").counter().count()).isEqualTo(2.0d);
        assertThat(registry.get("rag.agent.run")
                .tag("engine-mode", AgentEngineSettingsNames.SELF_BUILT)
                .tag("outcome", "success").counter().count()).isEqualTo(2.0d);
        assertThat(registry.get("rag.agent.engine.switch")
                .tag("from-engine", AgentEngineSettingsNames.SPRING_AI)
                .tag("to-engine", AgentEngineSettingsNames.SELF_BUILT)
                .counter().count()).isEqualTo(1.0d);

        Map<String, AgentMetricsService.WindowStat> stats = service.windowStats();
        assertThat(stats).containsKeys(AgentEngineSettingsNames.SPRING_AI, AgentEngineSettingsNames.SELF_BUILT);
        assertThat(stats.get(AgentEngineSettingsNames.SPRING_AI).samples()).isEqualTo(2);
        assertThat(stats.get(AgentEngineSettingsNames.SELF_BUILT).samples()).isEqualTo(2);
        assertThat(service.lastEngine()).isEqualTo(AgentEngineSettingsNames.SELF_BUILT);
    }

    @Test
    @DisplayName("窗口统计：错误率与 P95 按窗口样本计算")
    void computesWindowStats() {
        service.recordRun(AgentEngineSettingsNames.SELF_BUILT, "self-built", true, 100L);
        service.recordRun(AgentEngineSettingsNames.SELF_BUILT, "self-built", true, 200L);
        service.recordRun(AgentEngineSettingsNames.SELF_BUILT, "self-built", true, 300L);
        service.recordRun(AgentEngineSettingsNames.SELF_BUILT, "self-built", false, 400L);

        AgentMetricsService.WindowStat stat = service.windowStats().get(AgentEngineSettingsNames.SELF_BUILT);
        assertThat(stat.samples()).isEqualTo(4);
        assertThat(stat.failures()).isEqualTo(1);
        assertThat(stat.errorRate()).isEqualTo(0.25d);
        assertThat(stat.p95Ms()).isEqualTo(400L);
        assertThat(stat.avgMs()).isEqualTo(250L);
    }

    @Test
    @DisplayName("审批与快照计数使用独立标签")
    void recordsApprovalAndSnapshot() {
        service.recordApproval("approved");
        service.recordApproval("rejected");
        service.recordSnapshot("pending");
        service.recordSnapshot("resumed");

        assertThat(registry.get("rag.agent.approval").tag("approval-status", "approved").counter().count())
                .isEqualTo(1.0d);
        assertThat(registry.get("rag.agent.approval").tag("approval-status", "rejected").counter().count())
                .isEqualTo(1.0d);
        assertThat(registry.get("rag.agent.snapshot").tag("snapshot-status", "pending").counter().count())
                .isEqualTo(1.0d);
        assertThat(registry.get("rag.agent.snapshot").tag("snapshot-status", "resumed").counter().count())
                .isEqualTo(1.0d);
    }

    /** 静态引擎名（避免测试依赖 AgentEngineSettings 的 Spring 装配）。 */
    private static final class AgentEngineSettingsNames {
        static final String SPRING_AI = "spring-ai-alibaba";
        static final String SELF_BUILT = "self-built";
    }

    /** 构造只返回固定值的 ObjectProvider。 */
    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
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
            public Iterator<T> iterator() {
                return java.util.List.of(value).iterator();
            }
        };
    }
}
